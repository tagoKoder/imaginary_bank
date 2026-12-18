package out

import "context"

// A private context marker for a vetted system-credit validation request.
// This marker is NOT an authorization grant; the downstream service still
// validates the signed M2M JWT and evaluates its own Cedar policy.
type serviceIdentityKey struct{}

func WithServiceIdentity(ctx context.Context) context.Context {
	return context.WithValue(ctx, serviceIdentityKey{}, true)
}

func ServiceIdentityRequired(ctx context.Context) bool {
	v, _ := ctx.Value(serviceIdentityKey{}).(bool)
	return v
}
