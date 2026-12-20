package jwtvalidator

import (
    "context"
    "crypto/rand"
    "crypto/rsa"
    "testing"
    "strings"
    "time"

    "github.com/golang-jwt/jwt/v5"
)

func TestAccessTokenProfiles(t *testing.T) {
    key, err := rsa.GenerateKey(rand.Reader, 2048)
    if err != nil { t.Fatal(err) }
    now := time.Now()
    v := &Validator{Issuer: localKeycloakIssuer, Audience: "imaginary-bank-api",
        CacheTTL: time.Hour, cachedAt: now, keysByKID: map[string]*rsa.PublicKey{"test": &key.PublicKey},
        allowedClients: []string{"imaginary-bank-account-service"}, allowedScopes: []string{"system-credit"}}
    base := func() jwt.MapClaims {
        return jwt.MapClaims{"iss": v.Issuer,"aud": []string{v.Audience},"sub":"test-user",
            "exp": now.Add(time.Hour).Unix(),"typ":"Bearer","azp":localUserClient}
    }
    service := func(c jwt.MapClaims) {
        c["azp"]="imaginary-bank-account-service"
        c["preferred_username"]="service-account-imaginary-bank-account-service"
        c["scope"]="system-credit"
    }
    for _, tc := range []struct {name string; mutate func(jwt.MapClaims); m2m, want bool}{
        {"user",func(c jwt.MapClaims){},false,true},
        {"id token",func(c jwt.MapClaims){c["typ"]="ID"},false,false},
        {"refresh token",func(c jwt.MapClaims){c["typ"]="Refresh"},false,false},
        {"wrong audience",func(c jwt.MapClaims){c["aud"]="other"},false,false},
        {"malformed audience",func(c jwt.MapClaims){c["aud"]=[]any{v.Audience,true}},false,false},
        {"wrong issuer",func(c jwt.MapClaims){c["iss"]="other"},false,false},
        {"missing expiry",func(c jwt.MapClaims){delete(c,"exp")},false,false},
        {"expired",func(c jwt.MapClaims){c["exp"]=now.Add(-time.Minute).Unix()},false,false},
        {"future nbf",func(c jwt.MapClaims){c["nbf"]=now.Add(time.Hour).Unix()},false,false},
        {"missing subject",func(c jwt.MapClaims){delete(c,"sub")},false,false},
        {"other client",func(c jwt.MapClaims){c["azp"]="other"},false,false},
        {"conflicting client",func(c jwt.MapClaims){c["client_id"]="other"},false,false},
        {"service as user",service,false,false},
        {"user as service",func(c jwt.MapClaims){},true,false},
        {"service allowed",service,true,true},
        {"service without scope",func(c jwt.MapClaims){service(c);delete(c,"scope")},true,false},
        {"wrong service username",func(c jwt.MapClaims){service(c);c["preferred_username"]="user"},true,false},
        {"service with MFA",func(c jwt.MapClaims){service(c);c["amr"]=[]string{"pwd","otp"}},true,false},
    } {
        t.Run(tc.name,func(t *testing.T){
            c:=base();tc.mutate(c)
            token:=jwt.NewWithClaims(jwt.SigningMethodRS256,c);token.Header["kid"]="test"
            raw,err:=token.SignedString(key);if err!=nil{t.Fatal(err)}
            if tc.m2m { _,err=v.ValidateServiceBearer(context.Background(),"Bearer "+raw) } else { _,err=v.ValidateBearer(context.Background(),"Bearer "+raw) }
            if (err==nil)!=tc.want { t.Fatalf("accepted=%t want=%t error=%v",err==nil,tc.want,err) }
        })
    }
    signed:=jwt.NewWithClaims(jwt.SigningMethodHS256,base());signed.Header["kid"]="test"
    raw,err:=signed.SignedString([]byte("fixture-only"));if err!=nil{t.Fatal(err)}
    if _,err:=v.ValidateBearer(context.Background(),"Bearer "+raw);err==nil{t.Fatal("accepted HS256 token")}
    if _,err:=v.ValidateBearer(context.Background(),"");err==nil{t.Fatal("accepted missing token")}
    correct:=jwt.NewWithClaims(jwt.SigningMethodRS256,base());correct.Header["kid"]="test"
    valid,err:=correct.SignedString(key);if err!=nil{t.Fatal(err)}
    parts:=strings.Split(valid,".")
    first:="A";if parts[2][0]=='A'{first="B"}
    parts[2]=first+parts[2][1:]
    if _,err:=v.ValidateBearer(context.Background(),"Bearer "+strings.Join(parts,"."));err==nil{t.Fatal("accepted altered signature")}
}
