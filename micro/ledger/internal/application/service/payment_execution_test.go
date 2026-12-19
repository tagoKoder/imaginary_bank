package service

import (
 "testing"
 "github.com/google/uuid"
 "github.com/shopspring/decimal"
 dm "github.com/tagoKoder/ledger/internal/domain/model"
 in "github.com/tagoKoder/ledger/internal/domain/port/in"
)
func TestPaymentScopedIdempotency(t *testing.T) {
 a,b:=uuid.New(),uuid.New()
 if scopedPaymentKey(a,"test-key") == scopedPaymentKey(b,"test-key") { t.Fatal("cross-customer collision") }
 if scopedPaymentKey(a,"test-key") != scopedPaymentKey(a,"test-key") { t.Fatal("unstable key") }
 if scopedPaymentKey(a,"test-key") == scopedPaymentKey(a,"other-key") { t.Fatal("different intent key collides") }
}
func TestPaymentReplayPayload(t *testing.T) {
 customer,other,src,dst:=uuid.New(),uuid.New(),uuid.New(),uuid.New()
 amt:=decimal.RequireFromString("5.00")
 p:=&dm.Payment{ID:uuid.New(),CustomerID:&customer,SourceAccount:src,DestAccount:dst,Currency:"USD",Amount:amt}
 cmd:=in.PostPaymentCommand{SourceAccountID:src,DestinationAccount:dst,Currency:"USD"}
 if !samePayment(p,customer,cmd,amt) { t.Fatal("identical replay failed") }
 if samePayment(p,other,cmd,amt) { t.Fatal("cross-owner replay") }
 if samePayment(p,customer,cmd,decimal.NewFromInt(6)) { t.Fatal("changed amount accepted") }
 cmd.DestinationAccount=uuid.New()
 if samePayment(p,customer,cmd,amt) { t.Fatal("changed recipient accepted") }
}
