package gateway

import (
	"context"
	"errors"
	"strings"
	"time"

	identityv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/identity/v1"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	"google.golang.org/grpc/metadata"
)

// IdentityGRPCGateway implements the domain outbound port; it never trusts JWT customer claims.
type IdentityGRPCGateway struct {
	client  identityv1.PrincipalServiceClient
	timeout time.Duration
}

func NewIdentityGRPCGateway(client identityv1.PrincipalServiceClient, timeout time.Duration) *IdentityGRPCGateway {
	if timeout <= 0 {
		timeout = 3 * time.Second
	}
	return &IdentityGRPCGateway{client: client, timeout: timeout}
}

func (g *IdentityGRPCGateway) ResolvePrincipal(ctx context.Context, accessToken, purpose string) (out.VerifiedPrincipal, error) {
	var zero out.VerifiedPrincipal
	if strings.TrimSpace(accessToken) == "" {
		return zero, errors.New("missing user credential")
	}
	ctx2, cancel := context.WithTimeout(ctx, g.timeout)
	defer cancel()
	// Do not forward inbound metadata wholesale.
	ctx2 = metadata.NewOutgoingContext(ctx2, metadata.Pairs("authorization", "Bearer "+accessToken))
	resp, err := g.client.ResolvePrincipal(ctx2, &identityv1.ResolvePrincipalRequest{RequireCustomerLink: true, Purpose: purpose})
	if err != nil {
		return zero, err
	}
	if resp.GetSubjectIdOidc() == "" || resp.GetCustomerId() == "" || resp.GetUserStatus() != "ACTIVE" {
		return zero, errors.New("unverified principal")
	}
	return out.VerifiedPrincipal{Subject: resp.GetSubjectIdOidc(), CustomerID: resp.GetCustomerId(), UserStatus: resp.GetUserStatus(), Roles: resp.GetRoles()}, nil
}
