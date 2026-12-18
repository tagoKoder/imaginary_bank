package in

import "context"

type ResolveStatementAccessCommand struct{ AccountID, Subject, AccessToken string }
type ResolveStatementAccessResult struct {
	Subject, CustomerID, OwnerCustomerID, AccountID, AccountStatus, UserStatus string
	Roles                                                                      []string
}
type ResolveStatementAccessUseCase interface {
	ResolveStatementAccess(context.Context, ResolveStatementAccessCommand) (ResolveStatementAccessResult, error)
}
