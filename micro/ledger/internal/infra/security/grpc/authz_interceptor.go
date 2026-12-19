package securitygrpc

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"log"
 "os"
	"math/big"
	"strconv"
	"strings"
	"time"

	vptypes "github.com/aws/aws-sdk-go-v2/service/verifiedpermissions/types"
	"github.com/google/uuid"
	in "github.com/tagoKoder/ledger/internal/domain/port/in"
	"github.com/tagoKoder/ledger/internal/domain/port/out"
	"github.com/tagoKoder/ledger/internal/infra/config"
	"github.com/tagoKoder/ledger/internal/infra/security/authz"
	"github.com/tagoKoder/ledger/internal/infra/security/avp"
	"github.com/tagoKoder/ledger/internal/infra/security/cedar"
	authctx "github.com/tagoKoder/ledger/internal/infra/security/context"
	jwtvalidator "github.com/tagoKoder/ledger/internal/infra/security/jwt"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type Interceptor struct {
	jwt             *jwtvalidator.Validator
	avp             *avp.Client
	mode            string
	cedarPDP        *cedar.Client
	registry        *authz.Registry
	tpl             *authz.Templates
	audit           out.AuditPort
	statementAccess in.ResolveStatementAccessUseCase
	paymentAccess   in.ResolvePaymentAccessUseCase

	hashSaltIP string
	hashSaltUA string
}

func NewAuthzInterceptor(
	jwtv *jwtvalidator.Validator,
	avpc *avp.Client,
	reg *authz.Registry,
	tpl *authz.Templates,
	audit out.AuditPort,
	hashSaltIP, hashSaltUA string,
	cfg *config.Config,
	statementAccess in.ResolveStatementAccessUseCase,
	paymentAccess in.ResolvePaymentAccessUseCase,
) *Interceptor {
	mode := cfg.AuthzMode
	var local *cedar.Client
	if mode == "cedar" {
		// The shared key authenticates this process to the PDP, not the end-user.
		// Failure to configure Cedar always denies sensitive operations.
		local, _ = cedar.New(cfg.CedarPdpBaseURL, cfg.PdpSharedKey)
	}
	return &Interceptor{
		jwt: jwtv, avp: avpc, registry: reg, tpl: tpl, audit: audit,
		mode: mode, cedarPDP: local, statementAccess: statementAccess, paymentAccess: paymentAccess,
		hashSaltIP: hashSaltIP, hashSaltUA: hashSaltUA,
	}
}

func (i *Interceptor) Unary() grpc.UnaryServerInterceptor {
	return func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {

		// correlation id
		cid := readIncoming(ctx, "x-correlation-id")
		if cid == "" {
			cid = uuid.NewString()
		}
		ctx = authctx.WithCorrelationID(ctx, cid)
		_ = grpc.SetTrailer(ctx, metadata.Pairs("x-correlation-id", cid))

		// bypass infra
		if strings.HasPrefix(info.FullMethod, "/grpc.health.v1.Health/") ||
			strings.HasPrefix(info.FullMethod, "/grpc.reflection.v1alpha.ServerReflection/") {
			return handler(ctx, req)
		}

		def, ok := i.registry.Get(info.FullMethod)
		if !ok {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "route_not_registered", time.Now().UTC(), nil)
			return nil, status.Error(codes.PermissionDenied, "forbidden")
		}

		// PUBLIC: solo para operaciones explícitamente públicas.
		if def.Mode == authz.ModePublic {
			return handler(ctx, req)
		}

		authzHdr := readIncoming(ctx, "authorization")

		// M2M: validar firma, emisor, audiencia, cliente autorizado y
		// politica Cedar ANTES de ejecutar cualquier movimiento contable.
		if def.Mode == authz.ModeServiceOnly {
			const creditRoute = "/bank.ledgerpayments.v1.LedgerService/CreditAccountSystem"
			if info.FullMethod != creditRoute || def.ActionID != "ledger.accounts.credit_system" {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "unsupported_service_route", time.Now().UTC(), nil)
				return nil, status.Error(codes.PermissionDenied, "unsupported service operation")
			}
			claims, err := i.jwt.ValidateServiceBearer(ctx, authzHdr)
			if err != nil {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "service_authn_failed", time.Now().UTC(), nil)
				return nil, status.Error(codes.Unauthenticated, "invalid service credential")
			}
			if claims.ClientID != "imaginary-bank-account-service" || i.mode != "cedar" || i.cedarPDP == nil {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "service_not_authorized", time.Now().UTC(), nil)
				return nil, status.Error(codes.PermissionDenied, "service not authorized")
			}
			// Interfaz de getters generados por protoc: evita depender del paquete pb.
			credit, ok := req.(interface {
				GetAccountId() string
				GetIdempotencyKey() string
				GetCurrency() string
				GetAmount() string
				GetExternalRef() string
				GetReason() string
			})
			if !ok {
				return nil, status.Error(codes.InvalidArgument, "invalid system credit request")
			}
			accountID := credit.GetAccountId()
			ext := credit.GetExternalRef()
			idem := credit.GetIdempotencyKey()
			amount, amountOK := new(big.Rat).SetString(credit.GetAmount())
			bonus := big.NewRat(50, 1)
			// Contrato del onboarding: act:<registration UUID>:savings,
			// con clave de credito act:<UUID>:savings:opening_bonus.
			refOK := false
			if strings.HasPrefix(ext, "act:") && strings.HasSuffix(ext, ":savings") {
				idText := strings.TrimSuffix(strings.TrimPrefix(ext, "act:"), ":savings")
				_, parseErr := uuid.Parse(idText)
				refOK = parseErr == nil
			}
			_, accountErr := uuid.Parse(accountID)
			if accountErr != nil || !refOK || idem != ext+":opening_bonus" ||
				credit.GetCurrency() != "USD" || credit.GetReason() != "registration_bonus" ||
				!amountOK || amount.Cmp(bonus) != 0 {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "invalid_bonus_credit", time.Now().UTC(), nil)
				return nil, status.Error(codes.InvalidArgument, "invalid registration bonus")
			}
			ctx = authctx.WithRouteTemplate(ctx, "POST "+info.FullMethod)
			ctx = authctx.WithActionID(ctx, def.ActionID)
			ctx = authctx.WithIdempotencyKey(ctx, idem)
			ctx = authctx.WithAccessToken(ctx, bearerValue(authzHdr))
			allowed := i.cedarPDP.Allow(ctx, cedar.Request{
				Principal: cedarUID("Service", claims.ClientID),
				Action:    cedarUID("Action", def.ActionID),
				Resource:  cedarUID("SystemCredit", idem),
				Entities: []any{
					map[string]any{"uid": map[string]any{"type": "ImaginaryBank::Service", "id": claims.ClientID}, "attrs": map[string]any{"active": true, "client_id": claims.ClientID}, "parents": []any{}},
					map[string]any{"uid": map[string]any{"type": "ImaginaryBank::SystemCredit", "id": idem}, "attrs": map[string]any{"account_id": accountID, "currency": credit.GetCurrency(), "amount": "50.00", "external_ref": ext, "reason": credit.GetReason(), "idempotency_key": idem}, "parents": []any{}},
				},
				Context: map[string]any{"mfa_verified": false},
			})
			if !allowed {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "service_cedar_deny", time.Now().UTC(), map[string]any{"action": def.ActionID})
				return nil, status.Error(codes.PermissionDenied, "service policy denied")
			}
			ctx = authctx.WithAuthzDecision(ctx, "ALLOW")
			resp, hErr := handler(ctx, req)
			outcome := "ok"
			if hErr != nil {
				outcome = "handler_error"
			}
			i.bestEffortAudit(ctx, info.FullMethod, "ALLOW", outcome, time.Now().UTC(), map[string]any{"action": def.ActionID, "client_id": claims.ClientID})
			return resp, hErr
		}

		// Token de usuario requerido para AUTHN_ONLY/AUTHZ.
		claims, err := i.jwt.ValidateBearer(ctx, authzHdr)

		if err != nil {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "authn_failed", time.Now().UTC(), map[string]any{"err": err.Error()})
			return nil, status.Error(codes.Unauthenticated, "unauthenticated")
		}
		ctx = authctx.WithAccessToken(ctx, bearerValue(authzHdr))
		ctx = authctx.WithActor(ctx, authctx.Actor{
			Subject:    claims.Subject,
			CustomerID: claims.CustomerID,
			Roles:      claims.Roles,
			MFA:        claims.MFA,
		})

		// context (hash)
		ip := readIncoming(ctx, "x-forwarded-for")
		ua := readIncoming(ctx, "user-agent")
		ctx = authctx.WithIPHash(ctx, shaHex(ip+i.hashSaltIP))
		ctx = authctx.WithUAHash(ctx, shaHex(ua+i.hashSaltUA))

		// route template
		ctx = authctx.WithRouteTemplate(ctx, "CALL "+info.FullMethod)
		ctx = authctx.WithActionID(ctx, def.ActionID)

		// idempotency key: intenta leer campo genérico
		if k := authz.ExtractStringField(req, "IdempotencyKey"); k != "" {
			ctx = authctx.WithIdempotencyKey(ctx, k)
		} else if k := authz.ExtractStringField(req, "idempotency_key"); k != "" {
			ctx = authctx.WithIdempotencyKey(ctx, k)
		}

		// AUTHN_ONLY
		if def.Mode == authz.ModeAuthnOnly {
			return handler(ctx, req)
		}

		// AUTHZ: statement ownership is resolved via the application use case,
		// never via optional JWT customer_id / active claims.
		statementOwner := ""
		// ACTIVE for statement is established by the application use case, not by editing JWT claims.
		principalActive := claims.Active
		if def.ResourceTemplate == authz.T_ACCOUNT_STATEMENT {
			if i.statementAccess == nil {
				return nil, status.Error(codes.PermissionDenied, "forbidden")
			}
			accountID := authz.ExtractStringField(req, "AccountId")
			if accountID == "" {
				return nil, status.Error(codes.InvalidArgument, "account_id required")
			}
			verified, resolveErr := i.statementAccess.ResolveStatementAccess(ctx, in.ResolveStatementAccessCommand{
				AccountID: accountID, Subject: claims.Subject, AccessToken: bearerValue(authzHdr),
			})
			if resolveErr != nil {
				log.Printf("AUTHZ_DENY stage=statement_access reason=unverified method=%s", info.FullMethod)
				return nil, status.Error(codes.PermissionDenied, "forbidden")
			}
			ctx = authctx.WithActor(ctx, authctx.Actor{Subject: claims.Subject, CustomerID: verified.CustomerID, Roles: verified.Roles, MFA: claims.MFA})
			// Status comes from Identity's server-side state, not a JWT claim.
			statementOwner = verified.OwnerCustomerID
			principalActive = true
			log.Printf("AUTHZ_TRACE stage=statement_access_verified method=%s", info.FullMethod)
		}

		var paymentOwner string
		if def.ResourceTemplate == authz.T_PAYMENT_NEW {
			if i.mode != "cedar" || i.paymentAccess == nil {
				return nil, status.Error(codes.PermissionDenied, "forbidden")
			}
			payment, ok := req.(interface {
				GetSourceAccountId() string
				GetDestinationAccountId() string
			})
			if !ok {
				return nil, status.Error(codes.InvalidArgument, "invalid payment")
			}
			verified, resolveErr := i.paymentAccess.ResolvePaymentAccess(ctx, in.ResolvePaymentAccessCommand{SourceAccountID: payment.GetSourceAccountId(), DestinationAccountID: payment.GetDestinationAccountId(), Subject: claims.Subject, AccessToken: bearerValue(authzHdr)})
			if resolveErr != nil {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "payment_access_denied", time.Now().UTC(), nil)
				return nil, status.Error(codes.PermissionDenied, "PAYMENT_AUTHORIZATION_DENIED")
			}
			ctx = authctx.WithActor(ctx, authctx.Actor{Subject: claims.Subject, CustomerID: verified.CustomerID, Roles: verified.Roles, MFA: claims.MFA})
			paymentOwner = verified.OwnerCustomerID
			principalActive = true
			log.Printf("AUTHZ_TRACE stage=payment_access_verified mfa_verified=%t method=%s", claims.MFA, info.FullMethod)
			// Only after server-side identity, ownership and account status checks.
			// This is a pre-execution rejection; Cedar still enforces MFA on allowed requests.
			if !claims.MFA {
				log.Printf("PAYMENT_AUTHZ decision=DENY reason=mfa_required executed=false method=%s", info.FullMethod)
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "payment_mfa_required", time.Now().UTC(), nil)
				return nil, status.Error(codes.PermissionDenied, "PAYMENT_MFA_REQUIRED")
			}
		}
        if def.ResourceTemplate == authz.T_PAYMENT_BY_ID && i.mode == "cedar" {
            if i.paymentAccess == nil { return nil,status.Error(codes.PermissionDenied,"forbidden") }
            verified, err := i.paymentAccess.ResolvePaymentPrincipal(ctx, claims.Subject,bearerValue(authzHdr))
            if err != nil { return nil,status.Error(codes.PermissionDenied,"forbidden") }
            ctx=authctx.WithActor(ctx,authctx.Actor{Subject:claims.Subject,CustomerID:verified.CustomerID,Roles:verified.Roles,MFA:claims.MFA})
            principalActive=true
        }
        resolved, err := i.tpl.Resolve(ctx, def.ResourceTemplate, req)
		if err != nil {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "resource_resolve_error", time.Now().UTC(), map[string]any{"err": err.Error()})
			return nil, status.Error(codes.PermissionDenied, "forbidden")
		}

		if def.ResourceTemplate == authz.T_ACCOUNT_STATEMENT {
			// The use case has already matched Identity's linked customer to
			// Account's ownership. Only for this route, that verified value is
			// now the trusted resource owner for Cedar.
			resolved.OwnerCustomerID = statementOwner
		}
		if def.ResourceTemplate == authz.T_PAYMENT_NEW {
			resolved.OwnerCustomerID = paymentOwner
		}
		actor := authctx.ActorFrom(ctx)
		if def.RequireCustomerLink && actor.CustomerID == "" {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "customer_link_missing", time.Now().UTC(), nil)
			return nil, status.Error(codes.PermissionDenied, "forbidden")
		}

		avpCtx := map[string]vptypes.AttributeValue{
			"correlation_id": &vptypes.AttributeValueMemberString{Value: cid},
			"route_template": &vptypes.AttributeValueMemberString{Value: authctx.RouteTemplate(ctx)},
			"ip_hash":        &vptypes.AttributeValueMemberString{Value: authctx.IPHash(ctx)},
			"ua_hash":        &vptypes.AttributeValueMemberString{Value: authctx.UAHash(ctx)},
		}
		if actor.CustomerID != "" {
			avpCtx["customer_id"] = &vptypes.AttributeValueMemberString{Value: actor.CustomerID}
		}
		if resolved.OwnerCustomerID != "" {
			avpCtx["owner_customer_id"] = &vptypes.AttributeValueMemberString{Value: resolved.OwnerCustomerID}
		}
		if ik := authctx.IdempotencyKey(ctx); ik != "" {
			avpCtx["idempotency_key"] = &vptypes.AttributeValueMemberString{Value: ik}
		}
		for k, v := range resolved.ContextAttrs {
			avpCtx[k] = v
		}

		// Local Cedar PDP never receives a fabricated owner. Missing owner
		// always denies: this is essential for BOLA protection.
		if i.mode == "cedar" {
			log.Printf(
				"AUTHZ_DIAG method=%s action=%s "+
					"has_subject=%t has_customer_link=%t "+
					"has_owner=%t has_resource=%t",
				info.FullMethod,
				def.ActionID,
				actor.Subject != "",
				actor.CustomerID != "",
				resolved.OwnerCustomerID != "",
				resolved.ResourceID != "" && resolved.ResourceID != "new",
			)
			if !principalActive {
				return nil, status.Error(codes.PermissionDenied, "account status not verified")
			}
			if i.cedarPDP == nil || actor.Subject == "" || actor.CustomerID == "" || resolved.OwnerCustomerID == "" || resolved.ResourceID == "" || resolved.ResourceID == "new" {
				return nil, status.Error(codes.PermissionDenied, "forbidden")
			}
			allowed := i.cedarPDP.Allow(ctx, cedar.Request{
				Principal: cedarUID("User", actor.Subject),
				Action:    cedarUID("Action", def.ActionID),
				Resource:  cedarUID(resolved.ResourceType, resolved.ResourceID),
				Entities: []any{
					map[string]any{
						"uid":     map[string]any{"type": "ImaginaryBank::User", "id": actor.Subject},
						"attrs":   map[string]any{"customer_id": actor.CustomerID, "active": principalActive},
						"parents": []any{},
					},
					map[string]any{
						"uid":     map[string]any{"type": "ImaginaryBank::" + resolved.ResourceType, "id": resolved.ResourceID},
						"attrs":   map[string]any{"owner_customer_id": resolved.OwnerCustomerID},
						"parents": []any{},
					},
				},
				Context: map[string]any{"mfa_verified": actor.MFA},
			})
			log.Printf("AUTHZ_CEDAR stage=decision method=%s action=%s allow=%t", info.FullMethod, def.ActionID, allowed)
			if !allowed {
				i.bestEffortAudit(ctx, info.FullMethod, "DENY", "cedar_deny", time.Now().UTC(), nil)
				if def.ResourceTemplate == authz.T_PAYMENT_NEW {
					return nil, status.Error(codes.PermissionDenied, "PAYMENT_AUTHORIZATION_DENIED")
				}
				return nil, status.Error(codes.PermissionDenied, "forbidden")
			}
			// Phase 2 authorization preflight only. No financial side effects until
			// reservation, idempotency and event delivery have been verified.
			if def.ResourceTemplate == authz.T_PAYMENT_NEW && os.Getenv("PAYMENT_EXECUTION_ENABLED") != "true" {
				log.Print("PAYMENT_PREFLIGHT authorization=ALLOW execution=BLOCKED")
				i.bestEffortAudit(ctx, info.FullMethod, "ALLOW", "payment_preflight_execution_blocked", time.Now().UTC(), nil)
				return nil, status.Error(codes.FailedPrecondition, "payment execution not enabled")
			}
			ctx = authctx.WithAuthzDecision(ctx, "ALLOW")
			resp, hErr := handler(ctx, req)
			if def.Critical {
				outcome := "cedar_allow"
                if hErr != nil { outcome = "handler_error" }
                i.bestEffortAudit(ctx, info.FullMethod, "ALLOW", outcome, time.Now().UTC(), nil)
			}
			return resp, hErr
		}
		if i.mode != "avp" || i.avp == nil {
			return nil, status.Error(codes.PermissionDenied, "unsupported authorization mode")
		}
		dec, err := i.avp.AuthorizeWithToken(ctx, authctx.AccessToken(ctx), authz.Action{ID: def.ActionID, RouteTemplate: authctx.RouteTemplate(ctx)}, authz.Resource{
			Type: resolved.ResourceType, ID: resolved.ResourceID, OwnerCustomerID: resolved.OwnerCustomerID,
		}, avpCtx)
		if err != nil {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "avp_error", time.Now().UTC(), map[string]any{"err": err.Error()})
			return nil, status.Error(codes.Internal, "authorization error")
		}

		ctx = authctx.WithAuthzDecision(ctx, string(dec.Decision))
		if dec.PolicyID != "" {
			ctx = authctx.WithAuthzPolicyID(ctx, dec.PolicyID)
		}
		if dec.Decision != avp.DecisionAllow {
			i.bestEffortAudit(ctx, info.FullMethod, "DENY", "not_authorized", time.Now().UTC(), map[string]any{
				"action": def.ActionID, "resource": map[string]any{"type": resolved.ResourceType, "id": resolved.ResourceID},
			})
			return nil, status.Error(codes.PermissionDenied, "forbidden")
		}

		resp, hErr := handler(ctx, req)

		if def.Critical {
			outcome := "ok"
			if hErr != nil {
				outcome = "handler_error"
			}
			i.bestEffortAudit(ctx, info.FullMethod, "ALLOW", outcome, time.Now().UTC(), map[string]any{"action": def.ActionID})
		}

		return resp, hErr
	}
}

func (i *Interceptor) bestEffortAudit(ctx context.Context, fullMethod, decision, outcome string, at time.Time, extra map[string]any) {
	if i.audit == nil {
		return
	}
	_ = i.audit.Record(ctx, "AUTHZ", fullMethod, at, map[string]any{
		"decision":       decision,
		"outcome":        outcome,
		"correlation_id": authctx.CorrelationID(ctx),
		"route_template": authctx.RouteTemplate(ctx),
		"action_id":      authctx.ActionID(ctx),
		"policy_id":      authctx.AuthzPolicyID(ctx),
		"ip_hash":        authctx.IPHash(ctx),
		"ua_hash":        authctx.UAHash(ctx),
		"extra":          extra,
	})
}

func readIncoming(ctx context.Context, key string) string {
	md, ok := metadata.FromIncomingContext(ctx)
	if !ok {
		return ""
	}
	vs := md.Get(strings.ToLower(key))
	if len(vs) == 0 {
		return ""
	}
	return vs[0]
}
func bearerValue(header string) string {
	h := strings.TrimSpace(header)
	if strings.HasPrefix(strings.ToLower(h), "bearer ") {
		return strings.TrimSpace(h[len("bearer "):])
	}
	return ""
}
func shaHex(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

// cedarUID quotes identifiers so JWT claim values cannot forge entity syntax.
func cedarUID(entityType, id string) string {
	return "ImaginaryBank::" + entityType + "::" + strconv.Quote(id)
}
