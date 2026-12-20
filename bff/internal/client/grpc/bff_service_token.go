package grpc

import (
    "context"
    "encoding/json"
    "errors"
    "io"
    "net/http"
    "net/url"
    "strings"
    "time"

    "github.com/tagoKoder/bff/internal/config"
    "google.golang.org/grpc"
    "google.golang.org/grpc/codes"
    "google.golang.org/grpc/metadata"
    "google.golang.org/grpc/status"
)

const localServiceEndpoint = "http://auth.imaginarybank.test:8180/realms/imaginary-bank/protocol/openid-connect/token"
const localBffClient = "imaginary-bank-bff-service"

type bffServiceProvider struct {
    endpoint, id, secret string
    client *http.Client
    gate chan struct{}
    token string
    refreshAt time.Time
}

func newBffServiceProvider(cfg config.Config) (*bffServiceProvider, error) {
    if cfg.Env != "local" {
        // No production Cognito M2M deployment contract is configured yet.
        return nil, errors.New("BFF service authorization requires production M2M configuration")
    }
    if cfg.BffServiceTokenURL != localServiceEndpoint || cfg.BffServiceClientID != localBffClient || strings.TrimSpace(cfg.BffServiceSecret) == "" {
        return nil, errors.New("missing or invalid local BFF service OAuth configuration; synchronize Keycloak")
    }
    return &bffServiceProvider{
        endpoint: cfg.BffServiceTokenURL, id: cfg.BffServiceClientID, secret: cfg.BffServiceSecret,
        gate: make(chan struct{}, 1),
        client: &http.Client{
            Timeout: 4*time.Second,
            Transport: &http.Transport{Proxy:nil},
            CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
        },
    }, nil
}

func (p *bffServiceProvider) AccessToken(ctx context.Context) (string, error) {
    select {
    case p.gate <- struct{}{}:
        defer func(){ <-p.gate }()
    case <-ctx.Done():
        return "", ctx.Err()
    }
    if err := ctx.Err(); err != nil { return "", err }
    if p.token != "" && time.Now().Before(p.refreshAt) { return p.token, nil }
    requestedAt := time.Now()
    form := url.Values{"grant_type": {"client_credentials"}}
    req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.endpoint, strings.NewReader(form.Encode()))
    if err != nil { return "", errors.New("invalid service token request") }
    req.SetBasicAuth(p.id,p.secret)
    req.Header.Set("Content-Type","application/x-www-form-urlencoded")
    req.Header.Set("Accept","application/json")
    resp, err := p.client.Do(req)
    if err != nil { return "", errors.New("service token endpoint unavailable") }
    defer resp.Body.Close()
    if resp.StatusCode != http.StatusOK { return "", errors.New("service token endpoint rejected request") }
    var body struct {
        AccessToken string `json:"access_token"`
        TokenType string `json:"token_type"`
        ExpiresIn int64 `json:"expires_in"`
    }
    if json.NewDecoder(io.LimitReader(resp.Body, 64*1024)).Decode(&body) != nil ||
        strings.TrimSpace(body.AccessToken) == "" || !strings.EqualFold(body.TokenType,"Bearer") ||
        body.ExpiresIn < 2 || body.ExpiresIn > 86400 {
        return "", errors.New("invalid service token response")
    }
    margin := body.ExpiresIn/10
    if margin < 1 { margin = 1 }
    if margin > 30 { margin = 30 }
    refreshAt := requestedAt.Add(time.Duration(body.ExpiresIn-margin)*time.Second)
    if !time.Now().Before(refreshAt) { return "", errors.New("service token response expired") }
    p.token, p.refreshAt = body.AccessToken, refreshAt
    return p.token,nil
}

// Only the Identity connection uses this interceptor; it runs AFTER the
// ordinary context metadata interceptor. Never propagate the technical token
// to Account, Ledger, a user-specific Identity RPC or an HTTP response.
func isBffServiceMethod(method string) bool {
    switch method {
    case "/bank.identity.v1.OidcAuthService/StartOidcLogin",
        "/bank.identity.v1.OidcAuthService/CompleteOidcLogin",
        "/bank.identity.v1.OidcAuthService/GetSessionInfo",
        "/bank.identity.v1.OidcAuthService/RefreshSession",
        "/bank.identity.v1.OidcAuthService/LogoutSession",
        "/bank.identity.v1.OnboardingService/StartRegistration",
        "/bank.identity.v1.OnboardingService/VerifyRegistrationEmail",
        "/bank.identity.v1.OnboardingService/ConfirmRegistrationKyc":
        return true
    }
    return false
}
type serviceTokenSource interface { AccessToken(context.Context) (string,error) }

func identityServiceInterceptor(provider serviceTokenSource) grpc.UnaryClientInterceptor {
    return func(ctx context.Context, method string, req, reply any, cc *grpc.ClientConn, invoker grpc.UnaryInvoker, opts ...grpc.CallOption) error {
        if !isBffServiceMethod(method) {
            return invoker(ctx, method, req, reply, cc, opts...)
        }
        token, err := provider.AccessToken(ctx)
        if err != nil || strings.TrimSpace(token) == "" {
            return status.Error(codes.Unavailable,"Identity service credential unavailable")
        }
        md, _ := metadata.FromOutgoingContext(ctx)
        if md == nil { md = metadata.MD{} }
        md.Set("authorization","Bearer "+token)
        return invoker(metadata.NewOutgoingContext(ctx,md),method,req,reply,cc,opts...)
    }
}
