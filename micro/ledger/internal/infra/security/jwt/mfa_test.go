package jwtvalidator

import "testing"

func TestVerifiedMFA(t *testing.T) {
	cases := []struct {
		name string
		raw  any
		want bool
	}{
		{"missing", nil, false}, {"password", []any{"pwd"}, false}, {"otp", []any{"otp"}, false}, {"both", []any{"pwd", "otp"}, true}, {"explicit", []any{"mfa"}, true}, {"scalar", "mfa", false}, {"duplicate", []any{"pwd", "pwd"}, false}, {"malformed", []any{"mfa", true}, false}, {"unknown", []any{"pwd", "sms"}, false}, {"empty", []any{}, false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := verifiedMFA(c.raw); got != c.want {
				t.Fatalf("got %v want %v", got, c.want)
			}
		})
	}
}
