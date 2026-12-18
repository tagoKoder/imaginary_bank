package service

import (
	"context"
	"errors"
	"log"
	"strings"

	"github.com/google/uuid"
	in "github.com/tagoKoder/ledger/internal/domain/port/in"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
	"google.golang.org/grpc/status"
)

var ErrStatementAccessDenied = errors.New("statement access denied")

type StatementAccessService struct {
	identity out.IdentityPrincipalPort
	accounts out.AccountOwnershipPort
}

func NewStatementAccessService(identity out.IdentityPrincipalPort, accounts out.AccountOwnershipPort) *StatementAccessService {
	return &StatementAccessService{identity: identity, accounts: accounts}
}
func (s *StatementAccessService) ResolveStatementAccess(ctx context.Context, cmd in.ResolveStatementAccessCommand) (in.ResolveStatementAccessResult, error) {
	var zero in.ResolveStatementAccessResult
	if cmd.Subject == "" || cmd.AccessToken == "" {
		return zero, ErrStatementAccessDenied
	}
	id, err := uuid.Parse(cmd.AccountID)
	if err != nil {
		return zero, ErrStatementAccessDenied
	}
	p, err := s.identity.ResolvePrincipal(ctx, cmd.AccessToken, "ledger.statement.list")
	if err != nil {
		if st, ok := status.FromError(err); ok {
			log.Printf(
				"STATEMENT_ACCESS stage=ownership_error grpc_code=%s",
				st.Code(),
			)
		} else {
			log.Printf(
				"STATEMENT_ACCESS stage=ownership_error error_type=%T",
				err,
			)
		}
		log.Printf(
			"STATEMENT_ACCESS stage=identity_result success=false error_type=%T",
			err,
		)
	} else {
		log.Printf(
			"STATEMENT_ACCESS stage=identity_result success=true "+
				"subject_matches=%t has_customer=%t active=%t",
			p.Subject == cmd.Subject,
			p.CustomerID != "",
			p.UserStatus == "ACTIVE",
		)
	}
	if err != nil || p.Subject != cmd.Subject || p.CustomerID == "" || !strings.EqualFold(p.UserStatus, "ACTIVE") {
		return zero, ErrStatementAccessDenied
	}
	owner, err := s.accounts.ResolveAccountOwnership(ctx, id.String())
	if err != nil {
		if st, ok := status.FromError(err); ok {
			log.Printf(
				"STATEMENT_ACCESS stage=ownership_error grpc_code=%s",
				st.Code(),
			)
		} else {
			log.Printf(
				"STATEMENT_ACCESS stage=ownership_error error_type=%T",
				err,
			)
		}
		log.Printf(
			"STATEMENT_ACCESS stage=ownership_result success=false error_type=%T",
			err,
		)
	} else {
		log.Printf(
			"STATEMENT_ACCESS stage=ownership_result success=true "+
				"account_matches=%t has_owner=%t owner_matches=%t",
			owner.AccountID == id.String(),
			owner.OwnerCustomerID != "",
			owner.OwnerCustomerID == p.CustomerID,
		)
	}
	if err != nil || owner.AccountID != id.String() || owner.OwnerCustomerID == "" || owner.OwnerCustomerID != p.CustomerID {
		return zero, ErrStatementAccessDenied
	}
	if !strings.EqualFold(owner.AccountStatus, "active") {
		return zero, ErrStatementAccessDenied
	}
	return in.ResolveStatementAccessResult{Subject: p.Subject, CustomerID: p.CustomerID, OwnerCustomerID: owner.OwnerCustomerID, AccountID: owner.AccountID, AccountStatus: owner.AccountStatus, UserStatus: p.UserStatus, Roles: p.Roles}, nil
}
