package in

import "context"

type ResolvePaymentAccessCommand struct {
	SourceAccountID, DestinationAccountID, Subject, AccessToken string
}
type ResolvePaymentAccessResult struct {
	Subject, CustomerID, OwnerCustomerID, AccountID, AccountStatus, UserStatus string
	Roles                                                                      []string
}
type ResolvePaymentAccessUseCase interface {
	ResolvePaymentAccess(context.Context, ResolvePaymentAccessCommand) (ResolvePaymentAccessResult, error)
 ResolvePaymentPrincipal(context.Context,string,string) (ResolvePaymentAccessResult,error)
}
