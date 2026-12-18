package service

import (
	"context"
	"errors"
	"github.com/google/uuid"
	in "github.com/tagoKoder/ledger/internal/domain/port/in"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	"log"
	"strings"
)

var ErrPaymentAccessDenied = errors.New("payment access denied")

type PaymentAccessService struct {
	identity out.IdentityPrincipalPort
	accounts out.AccountOwnershipPort
}

func NewPaymentAccessService(identity out.IdentityPrincipalPort, accounts out.AccountOwnershipPort) *PaymentAccessService {
	return &PaymentAccessService{identity: identity, accounts: accounts}
}
func (s *PaymentAccessService) ResolvePaymentAccess(ctx context.Context, cmd in.ResolvePaymentAccessCommand) (in.ResolvePaymentAccessResult, error) {
	var zero in.ResolvePaymentAccessResult
	deny := func(stage string) (in.ResolvePaymentAccessResult, error) {
		log.Printf("PAYMENT_ACCESS stage=%s allow=false", stage)
		return zero, ErrPaymentAccessDenied
	}
	src, e := uuid.Parse(cmd.SourceAccountID)
	dst, f := uuid.Parse(cmd.DestinationAccountID)
	if e != nil || f != nil || src == uuid.Nil || dst == uuid.Nil || src == dst || cmd.Subject == "" || cmd.AccessToken == "" || s.identity == nil || s.accounts == nil {
		return deny("input")
	}
	p, err := s.identity.ResolvePrincipal(ctx, cmd.AccessToken, "ledger.payments.post")
	if err != nil || p.Subject != cmd.Subject || p.CustomerID == "" || !strings.EqualFold(p.UserStatus, "ACTIVE") {
		return deny("identity")
	}
	customer, err := uuid.Parse(p.CustomerID)
	if err != nil || customer == uuid.Nil {
		return deny("customer")
	}
	owner, err := s.accounts.ResolveAccountOwnership(ctx, src.String())
	if err != nil || owner.AccountID != src.String() || owner.OwnerCustomerID != p.CustomerID || !strings.EqualFold(owner.AccountStatus, "active") {
		return deny("source")
	}
	recipient, err := s.accounts.ResolveAccountOwnership(ctx, dst.String())
	if err != nil || recipient.AccountID != dst.String() || recipient.OwnerCustomerID == "" || !strings.EqualFold(recipient.AccountStatus, "active") {
		return deny("destination")
	}
	log.Print("PAYMENT_ACCESS stage=verified allow=true")
	return in.ResolvePaymentAccessResult{Subject: p.Subject, CustomerID: p.CustomerID, OwnerCustomerID: owner.OwnerCustomerID, AccountID: owner.AccountID, AccountStatus: owner.AccountStatus, UserStatus: p.UserStatus, Roles: p.Roles}, nil
}

// ResolvePaymentPrincipal is used for GET; ownership is obtained from Ledger's
// persisted payment, never from user input or the JWT customer claim.
func (s *PaymentAccessService) ResolvePaymentPrincipal(ctx context.Context, subject, token string) (in.ResolvePaymentAccessResult,error) {
 var zero in.ResolvePaymentAccessResult
 if s.identity == nil || subject == "" || token == "" { return zero,ErrPaymentAccessDenied }
 p,err := s.identity.ResolvePrincipal(ctx,token,"ledger.payments.get")
 if err != nil || p.Subject != subject || !strings.EqualFold(p.UserStatus,"ACTIVE") { return zero,ErrPaymentAccessDenied }
 cid,e := uuid.Parse(p.CustomerID)
 if e != nil || cid == uuid.Nil { return zero,ErrPaymentAccessDenied }
 return in.ResolvePaymentAccessResult{Subject:p.Subject,CustomerID:p.CustomerID,Roles:p.Roles,UserStatus:p.UserStatus},nil
}
