package payments

import (
    "testing"
    "google.golang.org/grpc/codes"
    "google.golang.org/grpc/status"
)

func TestPaymentPreflightRejection(t *testing.T) {
    for _, tc := range []struct{ code codes.Code; message string; want bool }{
        {codes.PermissionDenied, "PAYMENT_MFA_REQUIRED", true},
        {codes.PermissionDenied, "PAYMENT_AUTHORIZATION_DENIED", true},
        {codes.PermissionDenied, "forbidden", false},
        {codes.Unavailable, "PAYMENT_MFA_REQUIRED", false},
        {codes.DeadlineExceeded, "timeout", false},
    } {
        response, ok := paymentPreflightRejection(status.Error(tc.code, tc.message), "test-cid")
        if ok != tc.want { t.Fatalf("%v: got %v want %v", tc, ok, tc.want) }
        if ok && response.Code != tc.message { t.Fatalf("unexpected code: %s", response.Code) }
    }
}
