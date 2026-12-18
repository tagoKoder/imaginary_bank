package out

import "context"

type AccountOwnership struct{ AccountID, OwnerCustomerID, AccountStatus string }
type AccountOwnershipPort interface {
	ResolveAccountOwnership(context.Context, string) (AccountOwnership, error)
}
