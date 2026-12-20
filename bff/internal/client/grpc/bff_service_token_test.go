package grpc

import (
    "context"
    "errors"
    "fmt"
    "net/http"
    "net/http/httptest"
    "testing"

    "github.com/tagoKoder/bff/internal/config"
    "google.golang.org/grpc"
    "google.golang.org/grpc/codes"
    "google.golang.org/grpc/metadata"
    "google.golang.org/grpc/status"
)

type fakeServiceSource struct { token string; err error }
func (f fakeServiceSource) AccessToken(context.Context)(string,error) { return f.token,f.err }

func TestBffCredentialRouting(t *testing.T) {
    for _, tc := range []struct{ method, want string }{
        {"/bank.identity.v1.OidcAuthService/GetSessionInfo","Bearer technical"},
        {"/bank.identity.v1.OidcAuthService/RefreshSession","Bearer technical"},
        {"/bank.identity.v1.OidcAuthService/LogoutSession","Bearer technical"},
        {"/bank.identity.v1.OidcAuthService/StartOidcLogin","Bearer technical"},
        {"/bank.identity.v1.OidcAuthService/CompleteOidcLogin","Bearer technical"},
        {"/bank.identity.v1.OnboardingService/StartRegistration","Bearer technical"},
        {"/bank.identity.v1.OnboardingService/VerifyRegistrationEmail","Bearer technical"},
        {"/bank.identity.v1.OnboardingService/ConfirmRegistrationKyc","Bearer technical"},
        {"/bank.identity.v1.OnboardingService/ActivateRegistration","Bearer user"},
        {"/bank.identity.v1.OnboardingService/LinkRegistrationIdentity","Bearer user"},
        {"/bank.identity.v1.PrincipalService/ResolvePrincipal","Bearer user"},
    } {
        t.Run(tc.method,func(t *testing.T){
            ctx := metadata.NewOutgoingContext(context.Background(),metadata.Pairs("authorization","Bearer user","x-correlation-id","test"))
            called := false
            err := identityServiceInterceptor(fakeServiceSource{token:"technical"})(ctx,tc.method,nil,nil,nil,
                func(c context.Context,_ string,_,_ any,_ *grpc.ClientConn,_ ...grpc.CallOption) error{
                    called = true
                    md,_ := metadata.FromOutgoingContext(c)
                    if got := md.Get("authorization"); len(got)!=1 || got[0]!=tc.want { t.Fatal("incorrect credential routing") }
                    if got := md.Get("x-correlation-id"); len(got)!=1 || got[0]!="test" { t.Fatal("correlation lost") }
                    return nil
                })
            if err!=nil || !called { t.Fatal("RPC not invoked") }
        })
    }
    err := identityServiceInterceptor(fakeServiceSource{err:errors.New("failure")})(context.Background(),"/bank.identity.v1.OidcAuthService/RefreshSession",nil,nil,nil,
        func(context.Context,string,any,any,*grpc.ClientConn,...grpc.CallOption) error { t.Fatal("must fail closed"); return nil })
    if status.Code(err)!=codes.Unavailable { t.Fatal("wrong error code") }
}

func TestBffServiceProviderCache(t *testing.T) {
    calls:=0
    server:=httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter,r *http.Request){
        calls++
        id,secret,ok:=r.BasicAuth()
        if !ok || id!=localBffClient || secret!="test-secret" || r.FormValue("grant_type")!="client_credentials" {
            w.WriteHeader(http.StatusUnauthorized); return
        }
        fmt.Fprint(w,`{"access_token":"test-token","token_type":"Bearer","expires_in":60}`)
    }))
    defer server.Close()
    p,err:=newBffServiceProvider(config.Config{Env:"local",BffServiceTokenURL:localServiceEndpoint,BffServiceClientID:localBffClient,BffServiceSecret:"test-secret"})
    if err!=nil { t.Fatal(err) }
    p.endpoint=server.URL
    for i:=0;i<2;i++ {
        token,err:=p.AccessToken(context.Background())
        if err!=nil || token!="test-token" { t.Fatal("token fetch failed") }
    }
    if calls!=1 { t.Fatal("token not cached") }
}
