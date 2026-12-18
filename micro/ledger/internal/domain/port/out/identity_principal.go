package out

import "context"

type VerifiedPrincipal struct {
	Subject, CustomerID, UserStatus string
	Roles                           []string
}
type IdentityPrincipalPort interface {
	ResolvePrincipal(context.Context, string, string) (VerifiedPrincipal, error)
}
