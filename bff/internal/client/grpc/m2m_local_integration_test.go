package grpc

import (
    "bufio"
    "context"
    "os"
    "path/filepath"
    "strings"
    "testing"
    "time"

    identityv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/identity/v1"
    "github.com/google/uuid"
    "github.com/tagoKoder/bff/internal/config"
    "google.golang.org/grpc"
    "google.golang.org/grpc/codes"
    "google.golang.org/grpc/credentials/insecure"
    "google.golang.org/grpc/metadata"
    "google.golang.org/grpc/status"
    "google.golang.org/protobuf/types/known/emptypb"
)

// Opt-in; loopback only. Does not log JWTs, create real users or post transfers.
func TestLocalM2MBoundaries(t *testing.T) {
    if os.Getenv("IMAGINARYBANK_M2M_INTEGRATION")!="1" { t.Skip("local integration opt-in required") }
    readToken:=func(file string) string {
        t.Helper()
        dir:=os.Getenv("IMAGINARYBANK_KEYCLOAK_GENERATED")
        if dir=="" { t.Fatal("missing generated env directory") }
        f,err:=os.Open(filepath.Join(dir,file))
        if err!=nil { t.Fatal("cannot read generated credentials") }
        defer f.Close()
        vars:=map[string]string{}
        sc:=bufio.NewScanner(f)
        for sc.Scan() {
            line:=strings.TrimPrefix(sc.Text(),"\uFEFF")
            k,v,ok:=strings.Cut(line,"=")
            if ok { vars[k]=v }
        }
        if sc.Err()!=nil { t.Fatal("cannot read generated credentials") }
        // Use the same provider implementation, but test other client IDs too.
        p,err:=newBffServiceProvider(config.Config{Env:"local",BffServiceTokenURL:localServiceEndpoint,
            BffServiceClientID:localBffClient,BffServiceSecret:vars["OIDC_SERVICE_CLIENT_SECRET"]})
        if err!=nil { t.Fatal("invalid local credentials") }
        p.id=vars["OIDC_SERVICE_CLIENT_ID"]
        ctx,cancel:=context.WithTimeout(context.Background(),8*time.Second)
        defer cancel()
        token,err:=p.AccessToken(ctx)
        if err!=nil { t.Fatal("failed to get test credential") }
        return token
    }
    bff:=readToken("bff-service.env")
    ledger:=readToken("ledger-service.env")
    account:=readToken("account-service.env")
    identity:=readToken("identity-service.env")
    connect:=func(addr string)*grpc.ClientConn{
        c,err:=grpc.NewClient(addr,grpc.WithTransportCredentials(insecure.NewCredentials()))
        if err!=nil { t.Fatal("local gRPC connection failed") }
        t.Cleanup(func(){c.Close()})
        return c
    }
    idConn:=connect("127.0.0.1:19091")
    accConn:=connect("127.0.0.1:19092")
    ledgerConn:=connect("127.0.0.1:19093")
    invoke:=func(c *grpc.ClientConn, method, token string, req, resp any) codes.Code{
        ctx,cancel:=context.WithTimeout(context.Background(),8*time.Second)
        defer cancel()
        if token!=""{ctx=metadata.NewOutgoingContext(ctx,metadata.Pairs("authorization","Bearer "+token))}
        return status.Code(c.Invoke(ctx,method,req,resp))
    }
    for _, method:=range []string{
        "/bank.identity.v1.OidcAuthService/StartOidcLogin",
        "/bank.identity.v1.OidcAuthService/CompleteOidcLogin",
        "/bank.identity.v1.OidcAuthService/GetSessionInfo",
        "/bank.identity.v1.OidcAuthService/RefreshSession",
        "/bank.identity.v1.OidcAuthService/LogoutSession",
        "/bank.identity.v1.OnboardingService/StartRegistration",
        "/bank.identity.v1.OnboardingService/VerifyRegistrationEmail",
        "/bank.identity.v1.OnboardingService/ConfirmRegistrationKyc",
    } {
        t.Run(method,func(t *testing.T){
            if code:=invoke(idConn,method,"",&emptypb.Empty{},&emptypb.Empty{});code!=codes.Unauthenticated{
                t.Fatalf("E10 missing credential: got %s",code)
            }
            for _, tok:=range []string{ledger,account,identity}{
                if code:=invoke(idConn,method,tok,&emptypb.Empty{},&emptypb.Empty{});code!=codes.PermissionDenied{
                    t.Fatalf("E11 other service: got %s",code)
                }
            }
        })
    }
    t.Run("ValidBFFReachesSessionHandler",func(t *testing.T){
        // Random nonexistent session: NOT_FOUND proves the PEP let the call reach the handler.
        req:=&identityv1.GetSessionInfoRequest{SessionId:uuid.NewString()}
        got:=invoke(idConn,"/bank.identity.v1.OidcAuthService/GetSessionInfo",bff,req,&identityv1.GetSessionInfoResponse{})
        if got!=codes.NotFound{t.Fatalf("expected NOT_FOUND after authorized lookup, got %s",got)}
    })
    t.Run("ForgedToken",func(t *testing.T){
        code:=invoke(idConn,"/bank.identity.v1.OidcAuthService/GetSessionInfo","invalid.jwt.value",&emptypb.Empty{},&emptypb.Empty{})
        if code!=codes.Unauthenticated {t.Fatalf("expected UNAUTHENTICATED, got %s",code)}
    })
    for _, route:=range []string{"/bank.identity.v1.OnboardingService/ActivateRegistration","/bank.identity.v1.OnboardingService/LinkRegistrationIdentity","/bank.identity.v1.PrincipalService/ResolvePrincipal"}{
        t.Run("BFFTechnicalNotUser"+route,func(t *testing.T){
            if code:=invoke(idConn,route,bff,&emptypb.Empty{},&emptypb.Empty{});code!=codes.PermissionDenied{t.Fatalf("expected DENIED, got %s",code)}
        })
    }
    for _, route:=range []string{"/bank.accounts.v1.CustomersService/CreateCustomer","/bank.accounts.v1.InternalAccountsService/ResolveAccountOwnership","/bank.accounts.v1.InternalAccountsService/ReserveHold"}{
        t.Run("BFFTechnicalNotAccountService"+route,func(t *testing.T){
            code:=invoke(accConn,route,bff,&emptypb.Empty{},&emptypb.Empty{})
            if code!=codes.PermissionDenied && code!=codes.Unauthenticated{t.Fatalf("expected DENIED, got %s",code)}
        })
    }
    t.Run("BFFTechnicalNotLedgerBonusService",func(t *testing.T){
        code:=invoke(ledgerConn,"/bank.ledgerpayments.v1.LedgerService/CreditAccountSystem",bff,&emptypb.Empty{},&emptypb.Empty{})
        if code!=codes.PermissionDenied && code!=codes.Unauthenticated{t.Fatalf("expected DENIED, got %s",code)}
    })
}
