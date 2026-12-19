package server

import (
    "net/url"
    "testing"
)

func TestInteractiveLocalLoginURL(t *testing.T) {
    issuer := "http://auth.imaginarybank.test:8180/realms/imaginary-bank"
    raw := issuer + "/protocol/openid-connect/auth?state=s&nonce=n&code_challenge=c&code_challenge_method=S256&prompt=none"
    got, err := interactiveLocalLoginURL("local", issuer, raw)
    if err != nil { t.Fatal(err) }
    u, err := url.Parse(got)
    if err != nil { t.Fatal(err) }
    q := u.Query()
    if q.Get("prompt") != "login" || q.Get("state") != "s" || q.Get("nonce") != "n" || q.Get("code_challenge") != "c" {
        t.Fatal("missing forced login or changed OIDC binding")
    }
    if _, err := interactiveLocalLoginURL("local", issuer, "https://other.test/auth"); err == nil { t.Fatal("accepted invalid endpoint") }
    if got, err := interactiveLocalLoginURL("prod", issuer, raw); err != nil || got != raw { t.Fatal("changed production login") }
}
