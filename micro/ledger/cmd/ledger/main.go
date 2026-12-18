// micro\ledger\cmd\ledger\main.go
package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"

	awscfg "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/eventbridge"
	"github.com/aws/aws-sdk-go-v2/service/verifiedpermissions"
	accountsv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/accounts/v1"
	identityv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/identity/v1"
	"github.com/tagoKoder/ledger/internal/application/service"
	"github.com/tagoKoder/ledger/internal/infra/config"
	"github.com/tagoKoder/ledger/internal/infra/in/grpc/handler"
	"github.com/tagoKoder/ledger/internal/infra/in/grpc/middleware"
	"github.com/tagoKoder/ledger/internal/infra/out/audit"
	"github.com/tagoKoder/ledger/internal/infra/out/gateway"
	"github.com/tagoKoder/ledger/internal/infra/out/messaging"
	gormdb "github.com/tagoKoder/ledger/internal/infra/out/persistence/gorm"
	gormuow "github.com/tagoKoder/ledger/internal/infra/out/persistence/gorm/uow"
	"github.com/tagoKoder/ledger/internal/infra/security/authz"
	"github.com/tagoKoder/ledger/internal/infra/security/avp"
	"github.com/tagoKoder/ledger/internal/infra/security/oauth"

	ledgerpb "github.com/tagoKoder/bank-contracts/gen/go/bank/ledgerpayments/v1"
	securitygrpc "github.com/tagoKoder/ledger/internal/infra/security/grpc"
	jwtvalidator "github.com/tagoKoder/ledger/internal/infra/security/jwt"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/reflection"
)

func main() {
	cfg := config.Load()

	if cfg.DBWriteDSN == "" {
		log.Fatal("DB_DSN (or DB_WRITE_DSN) is required")
	}

	mode := strings.ToLower(strings.TrimSpace(os.Getenv("AUTHZ_MODE")))
	if mode != "cedar" && mode != "avp" {
		log.Fatal("AUTHZ_MODE must explicitly equal cedar or avp")
	}
	if cfg.AppEnv != "local" && mode != "avp" {
		log.Fatal("non-local environment requires AUTHZ_MODE=avp")
	}
	if mode == "avp" && cfg.AVPPolicyStoreID == "" {
		log.Fatal("AVP_POLICY_STORE_ID required for AVP authorization")
	}
	if mode == "cedar" && (cfg.CedarPdpBaseURL == "" || len(cfg.PdpSharedKey) < 32) {
		log.Fatal("CEDAR_PDP_URL and PDP_SHARED_KEY required for Cedar authorization")
	}

	// DB
	writeDB, err := gormdb.New(cfg.DBWriteDSN)
	if err != nil {
		log.Fatalf("db write: %v", err)
	}
	log.Println("database connected (DSN omitted to protect credentials)")

	readDB := writeDB
	if cfg.DBReadDSN != "" {
		readDB, err = gormdb.New(cfg.DBReadDSN)
		if err != nil {
			log.Fatalf("db read: %v", err)
		}
	}

	// UoW (infra -> implements application.UnitOfWork)
	uow := gormuow.NewGormUnitOfWork(readDB, writeDB)

	// AWS SDK (EventBridge  AVP)
	awsCfg, err := awscfg.LoadDefaultConfig(
		context.Background(),
		awscfg.WithRegion(cfg.AWSRegion),
	)
	if err != nil {
		log.Fatalf("aws cfg: %v", err)
	}

	// EventBridge client  publisher
	ebOptions := []func(*eventbridge.Options){}

	if cfg.AppEnv == "local" {
		ebOptions = append(
			ebOptions,
			func(o *eventbridge.Options) {
				o.BaseEndpoint = aws.String(
					getEnvDefault("AWS_ENDPOINT_OVERRIDE", "http://localstack:4566"),
				)
			},
		)
	}

	eb := eventbridge.NewFromConfig(awsCfg, ebOptions...)
	pub := messaging.NewEventBridgePublisher(eb, cfg.DomainEventBusName, "ledger-payments")

	//vp := verifiedpermissions.NewFromConfig(awsCfg)

	// AuditPort: EventBridge best-effort (fallback a logs interno)
	auditPort := audit.NewEventBridgeAudit(
		eb,
		cfg.AuditEventBusName,
		cfg.AuditSource,
		cfg.AuditDetailType,
		cfg.ServiceName,
		cfg.AppEnv,
	)

	// Accounts gRPC client (internal)
	accountsConn, err := dialAccountsGRPC(cfg)
	if err != nil {
		log.Fatalf("accounts grpc dial to %s failed: %v", cfg.AccountsGrpcTarget, err)
	}
	defer accountsConn.Close()
	accountsClient := accountsv1.NewInternalAccountsServiceClient(accountsConn)
	tokenProvider, err := oauth.NewProvider(
		os.Getenv("OIDC_SERVICE_TOKEN_URL"),
		os.Getenv("OIDC_SERVICE_CLIENT_ID"),
		os.Getenv("OIDC_SERVICE_CLIENT_SECRET"),
		os.Getenv("OIDC_SERVICE_SCOPE"),
	)
	if err != nil {
		log.Fatalf("ledger service OAuth configuration: %v", err)
	}
	accountsGW := gateway.NewAccountsGRPCGateway(accountsClient, cfg.AccountsGrpcTimeout, tokenProvider)

	// ResolvePrincipal uses the end-user token. The M2M credential is used ONLY for
	// ResolveAccountOwnership, via the Accounts gateway above.
	identityTarget := getEnvDefault("IDENTITY_GRPC_TARGET", "identity:9091")
	identityTimeout := 3 * time.Second
	identityConn, err := dialIdentityGRPC(cfg.AppEnv, identityTarget)
	if err != nil {
		log.Fatalf("identity grpc connection failed: %v", err)
	}
	defer identityConn.Close()
	identityGW := gateway.NewIdentityGRPCGateway(identityv1.NewPrincipalServiceClient(identityConn), identityTimeout)
	statementAccessUC := service.NewStatementAccessService(identityGW, accountsGW)
	paymentAccessUC := service.NewPaymentAccessService(identityGW, accountsGW)

	// Application services
	paySvc := service.NewPaymentService(uow, accountsGW, auditPort)
 recoveryCtx, stopRecovery := context.WithCancel(context.Background())
 defer stopRecovery()
 if cfg.AppEnv == "local" && mode == "cedar" && os.Getenv("PAYMENT_EXECUTION_ENABLED") == "true" {
     go paySvc.RunRecovery(recoveryCtx)
 }
	ledSvc := service.NewLedgerAppService(uow, accountsGW, auditPort)

	// gRPC handlers
	payH := handler.NewPaymentsHandler(paySvc, paySvc)
	ledH := handler.NewLedgerHandler(ledSvc, ledSvc, ledSvc)

	// Outbox worker
	outboxWorker := messaging.NewOutboxWorker(uow, pub, cfg.OutboxBatchSize, cfg.OutboxPollInterval)
	outboxWorker.Start()

	jv := jwtvalidator.New(cfg.JWTIssuer, cfg.JWTAudience, cfg.JWTJWKSURL, &cfg)
	var avpClient *avp.Client
	if mode == "avp" {
		vp := verifiedpermissions.NewFromConfig(awsCfg)
		avpClient = avp.New(vp, cfg.AVPPolicyStoreID)
	}

	reg := authz.NewRegistry()
	tpl := authz.NewTemplates(uow)

	authzItc := securitygrpc.NewAuthzInterceptor(
		jv,
		avpClient,
		reg,
		tpl,
		auditPort,
		cfg.HashSaltIP,
		cfg.HashSaltUA,
		&cfg,
		statementAccessUC,
		paymentAccessUC,
	)

	// gRPC server
	lis, err := net.Listen("tcp", ":"+cfg.GrpcPort)
	if err != nil {
		log.Fatalf("listen: %v", err)
	}

	grpcSrv := grpc.NewServer(
		grpc.ChainUnaryInterceptor(
			middleware.NewUnaryErrorInterceptor(cfg.AppEnv),
			authzItc.Unary(),
		),
	)

	ledgerpb.RegisterPaymentsServiceServer(grpcSrv, payH)
	ledgerpb.RegisterLedgerServiceServer(grpcSrv, ledH)
	healthServer := health.NewServer()
	healthpb.RegisterHealthServer(grpcSrv, healthServer)
	healthServer.SetServingStatus("", healthpb.HealthCheckResponse_SERVING)
	if cfg.AppEnv == "local" {
		reflection.Register(grpcSrv)
	}

	// graceful shutdown
	go func() {
		log.Printf("ledger-payments gRPC listening on %s env=%s", cfg.GrpcPort, cfg.AppEnv)
		if err := grpcSrv.Serve(lis); err != nil {
			log.Fatalf("grpc serve: %v", err)
		}
	}()

	waitForShutdown(func() {
		stopRecovery()
        outboxWorker.Stop()
		stopped := make(chan struct{})
		go func() {
			grpcSrv.GracefulStop()
			close(stopped)
		}()
		select {
		case <-stopped:
		case <-time.After(5 * time.Second):
			grpcSrv.Stop()
		}
		_ = lis.Close()
		log.Println("shutdown complete")
	})
}

func waitForShutdown(fn func()) {
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM)
	<-ch
	fn()
}

func dialAccountsGRPC(cfg config.Config) (*grpc.ClientConn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	var tc credentials.TransportCredentials
	if cfg.AccountsGrpcInsecure {
		tc = insecure.NewCredentials()
	} else {
		if cfg.AccountsGrpcTLSCaFile == "" {
			return nil, fmt.Errorf("ACCOUNTS_GRPC_TLS_CA_FILE is required when ACCOUNTS_GRPC_INSECURE=false")
		}
		creds, err := credentials.NewClientTLSFromFile(cfg.AccountsGrpcTLSCaFile, cfg.AccountsGrpcTLSServerName)
		if err != nil {
			return nil, err
		}
		tc = creds
	}

	return grpc.DialContext(
		ctx,
		cfg.AccountsGrpcTarget,
		grpc.WithTransportCredentials(tc),
		grpc.WithBlock(),
	)
}
func getEnvDefault(name, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(name)); v != "" {
		return v
	}
	return fallback
}

// Transport security is mandatory outside local Docker. Do not use insecure
// transport for access tokens in AWS.
func dialIdentityGRPC(env, target string) (*grpc.ClientConn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	var tc credentials.TransportCredentials
	if env == "local" {
		tc = insecure.NewCredentials()
	} else {
		ca := os.Getenv("IDENTITY_GRPC_TLS_CA_FILE")
		if ca == "" {
			return nil, fmt.Errorf("IDENTITY_GRPC_TLS_CA_FILE required outside local")
		}
		c, err := credentials.NewClientTLSFromFile(ca, os.Getenv("IDENTITY_GRPC_TLS_SERVER_NAME"))
		if err != nil {
			return nil, err
		}
		tc = c
	}
	return grpc.DialContext(ctx, target, grpc.WithTransportCredentials(tc), grpc.WithBlock())
}
