package gateway

import (
	"context"
	"errors"
	"time"

	"github.com/sony/gobreaker"
	accountsv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/accounts/v1"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	authctx "github.com/tagoKoder/ledger/internal/infra/security/context"
	"google.golang.org/grpc/metadata"
)

type ServiceTokenProvider interface {
	AccessToken(context.Context) (string, error)
}

type AccountsGRPCGateway struct {
	client        accountsv1.InternalAccountsServiceClient
	timeout       time.Duration
	tokenProvider ServiceTokenProvider
	cb            *gobreaker.CircuitBreaker
}

func NewAccountsGRPCGateway(client accountsv1.InternalAccountsServiceClient, timeout time.Duration, provider ServiceTokenProvider) *AccountsGRPCGateway {
	if timeout <= 0 {
		timeout = 3 * time.Second
	}
	st := gobreaker.Settings{
		Name: "accounts-grpc", MaxRequests: 5, Interval: 30 * time.Second, Timeout: 10 * time.Second,
		ReadyToTrip: func(c gobreaker.Counts) bool { return c.ConsecutiveFailures >= 3 },
	}
	return &AccountsGRPCGateway{client: client, timeout: timeout, tokenProvider: provider, cb: gobreaker.NewCircuitBreaker(st)}
}

func (g *AccountsGRPCGateway) ValidateAccountsAndLimits(ctx context.Context, req *accountsv1.ValidateAccountsAndLimitsRequest) (*accountsv1.ValidateAccountsAndLimitsResponse, error) {
	x, e := g.cb.Execute(func() (any, error) {
		cctx, cancel, err := g.outgoing(ctx)
		if err != nil {
			return nil, err
		}
		defer cancel()
		return g.client.ValidateAccountsAndLimits(cctx, req)
	})
	if e != nil {
		return nil, e
	}
	return x.(*accountsv1.ValidateAccountsAndLimitsResponse), nil
}
func (g *AccountsGRPCGateway) ReserveHold(ctx context.Context, req *accountsv1.ReserveHoldRequest) (*accountsv1.ReserveHoldResponse, error) {
	x, e := g.cb.Execute(func() (any, error) {
		cctx, cancel, err := g.outgoing(ctx)
		if err != nil {
			return nil, err
		}
		defer cancel()
		return g.client.ReserveHold(cctx, req)
	})
	if e != nil {
		return nil, e
	}
	return x.(*accountsv1.ReserveHoldResponse), nil
}
func (g *AccountsGRPCGateway) ReleaseHold(ctx context.Context, req *accountsv1.ReleaseHoldRequest) (*accountsv1.ReleaseHoldResponse, error) {
	x, e := g.cb.Execute(func() (any, error) {
		cctx, cancel, err := g.outgoing(ctx)
		if err != nil {
			return nil, err
		}
		defer cancel()
		return g.client.ReleaseHold(cctx, req)
	})
	if e != nil {
		return nil, e
	}
	return x.(*accountsv1.ReleaseHoldResponse), nil
}
func (g *AccountsGRPCGateway) BatchGetAccountSummaries(ctx context.Context, req *accountsv1.BatchGetAccountSummariesRequest) (*accountsv1.BatchGetAccountSummariesResponse, error) {
	cctx, cancel, err := g.outgoing(ctx)
	if err != nil {
		return nil, err
	}
	defer cancel()
	return g.client.BatchGetAccountSummaries(cctx, req)
}
func (g *AccountsGRPCGateway) outgoing(ctx context.Context) (context.Context, context.CancelFunc, error) {
	ctx, cancel := context.WithTimeout(ctx, g.timeout)
	md := metadata.MD{}
	if out.ServiceIdentityRequired(ctx) {
		if g.tokenProvider == nil {
			cancel()
			return nil, nil, errors.New("ledger service OAuth provider not configured")
		}
		token, err := g.tokenProvider.AccessToken(ctx)
		if err != nil {
			cancel()
			return nil, nil, err
		}
		md.Set("authorization", "Bearer "+token)
	} else if token := authctx.AccessToken(ctx); token != "" {
		// User-facing requests keep their own user credential, never an M2M escalation.
		md.Set("authorization", "Bearer "+token)
	}
	if cid := authctx.CorrelationID(ctx); cid != "" {
		md.Set("x-correlation-id", cid)
	}
	if key := authctx.IdempotencyKey(ctx); key != "" {
		md.Set("idempotency-key", key)
	}
	return metadata.NewOutgoingContext(ctx, md), cancel, nil
}

// ResolveAccountOwnership uses a dedicated service credential even when the caller
// is an end-user request. The internal RPC is not reachable with user tokens.
func (g *AccountsGRPCGateway) ResolveAccountOwnership(ctx context.Context, accountID string) (out.AccountOwnership, error) {
	var zero out.AccountOwnership
	if g.tokenProvider == nil {
		return zero, errors.New("ledger M2M provider required")
	}
	ctx2, cancel := context.WithTimeout(ctx, g.timeout)
	defer cancel()
	token, err := g.tokenProvider.AccessToken(ctx2)
	if err != nil {
		return zero, err
	}
	md := metadata.Pairs("authorization", "Bearer "+token)
	if cid := authctx.CorrelationID(ctx); cid != "" {
		md.Set("x-correlation-id", cid)
	}
	ctx2 = metadata.NewOutgoingContext(ctx2, md)
	resp, err := g.client.ResolveAccountOwnership(ctx2, &accountsv1.ResolveAccountOwnershipRequest{AccountId: accountID})
	if err != nil {
		return zero, err
	}
	if resp.GetAccountId() != accountID || resp.GetOwnerCustomerId() == "" {
		return zero, errors.New("invalid ownership response")
	}
	return out.AccountOwnership{AccountID: resp.GetAccountId(), OwnerCustomerID: resp.GetOwnerCustomerId(), AccountStatus: resp.GetAccountStatus()}, nil
}
