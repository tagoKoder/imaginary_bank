package service

import (
	"context"
	in "github.com/tagoKoder/ledger/internal/domain/port/in"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	"testing"
)

type fakeIdentity struct{ cid string }

func (f fakeIdentity) ResolvePrincipal(_ context.Context, _, _ string) (out.VerifiedPrincipal, error) {
	return out.VerifiedPrincipal{Subject: "user-a", CustomerID: f.cid, UserStatus: "ACTIVE"}, nil
}

type fakeAccount struct{ cid string }

func (f fakeAccount) ResolveAccountOwnership(_ context.Context, id string) (out.AccountOwnership, error) {
	return out.AccountOwnership{AccountID: id, OwnerCustomerID: f.cid, AccountStatus: "active"}, nil
}
func TestStatementOwner(t *testing.T) {
	const id = "123e4567-e89b-12d3-a456-426614174000"
	cmd := in.ResolveStatementAccessCommand{AccountID: id, Subject: "user-a", AccessToken: "opaque-for-fake-only"}
	good := NewStatementAccessService(fakeIdentity{"customer-a"}, fakeAccount{"customer-a"})
	if _, err := good.ResolveStatementAccess(context.Background(), cmd); err != nil {
		t.Fatalf("owner denied: %v", err)
	}
	bad := NewStatementAccessService(fakeIdentity{"customer-a"}, fakeAccount{"customer-b"})
	if _, err := bad.ResolveStatementAccess(context.Background(), cmd); err == nil {
		t.Fatal("BOLA: non-owner allowed")
	}
}
