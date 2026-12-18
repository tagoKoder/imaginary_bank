package cedar

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestClientFailClosed(t *testing.T) {
	tests := []struct {
		body string
		code int
		want bool
	}{
		{`{"decision":"ALLOW","reason":"policy_allow"}`, 200, true},
		{`{"decision":"DENY","reason":"policy_deny"}`, 200, false},
		{`{"decision":"ALLOW"}`, 500, false},
		{`not-json`, 200, false},
	}
	for _, tc := range tests {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("x-pdp-key") != "012345678901234567890123456789ab" {
				t.Error("missing key")
			}
			w.WriteHeader(tc.code)
			_, _ = w.Write([]byte(tc.body))
		}))
		client, e := New(srv.URL, "012345678901234567890123456789ab")
		if e != nil {
			t.Fatal(e)
		}
		got := client.Allow(context.Background(), Request{Principal: `ImaginaryBank::User::"a"`, Action: `ImaginaryBank::Action::"accounts:read"`, Resource: `ImaginaryBank::Account::"x"`, Entities: map[string]any{"entities": []any{}}, Context: map[string]any{"mfa_verified": false}})
		if got != tc.want {
			t.Fatalf("got %t want %t", got, tc.want)
		}
		srv.Close()
	}
}
