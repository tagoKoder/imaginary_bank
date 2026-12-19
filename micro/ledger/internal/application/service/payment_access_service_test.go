package service

import (
	"context"
	"errors"
	in "github.com/tagoKoder/ledger/internal/domain/port/in"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	"testing"
)

const paySrc = "123e4567-e89b-12d3-a456-426614174000"
const payDst = "123e4567-e89b-12d3-a456-426614174001"
const payCustomer = "123e4567-e89b-12d3-a456-426614174002"
const payOther = "123e4567-e89b-12d3-a456-426614174003"

type paymentIdentityFake struct {
	subject, state string
	fail           bool
}

func (f paymentIdentityFake) ResolvePrincipal(_ context.Context, _, _ string) (out.VerifiedPrincipal, error) {
	if f.fail {
		return out.VerifiedPrincipal{}, errors.New("unavailable")
	}
	return out.VerifiedPrincipal{Subject: f.subject, CustomerID: payCustomer, UserStatus: f.state}, nil
}

type paymentAccountsFake struct {
	sourceOwner, destinationState string
	fail                          bool
}

func (f paymentAccountsFake) ResolveAccountOwnership(_ context.Context, id string) (out.AccountOwnership, error) {
	if f.fail {
		return out.AccountOwnership{}, errors.New("unavailable")
	}
	if id == paySrc {
		return out.AccountOwnership{AccountID: id, OwnerCustomerID: f.sourceOwner, AccountStatus: "active"}, nil
	}
	return out.AccountOwnership{AccountID: id, OwnerCustomerID: payOther, AccountStatus: f.destinationState}, nil
}
func TestPaymentAccess(t *testing.T) {
	for _, tc := range []struct {
		name, subject, state, owner, destState, dst string
		failIdentity, failAccounts, want            bool
	}{
		{"cross customer", "user-a", "ACTIVE", payCustomer, "active", payDst, false, false, true},
		{"BOLA", "user-a", "ACTIVE", payOther, "active", payDst, false, false, false},
		{"inactive user", "user-a", "INACTIVE", payCustomer, "active", payDst, false, false, false},
		{"subject mismatch", "user-b", "ACTIVE", payCustomer, "active", payDst, false, false, false},
		{"inactive destination", "user-a", "ACTIVE", payCustomer, "frozen", payDst, false, false, false},
		{"same account", "user-a", "ACTIVE", payCustomer, "active", paySrc, false, false, false},
		{"identity outage", "user-a", "ACTIVE", payCustomer, "active", payDst, true, false, false},
		{"account outage", "user-a", "ACTIVE", payCustomer, "active", payDst, false, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := NewPaymentAccessService(paymentIdentityFake{tc.subject, tc.state, tc.failIdentity}, paymentAccountsFake{tc.owner, tc.destState, tc.failAccounts})
			_, err := s.ResolvePaymentAccess(context.Background(), in.ResolvePaymentAccessCommand{SourceAccountID: paySrc, DestinationAccountID: tc.dst, Subject: "user-a", AccessToken: "fake"})
			if (err == nil) != tc.want {
				t.Fatalf("unexpected access result: %v", err)
			}
		})
	}
}
