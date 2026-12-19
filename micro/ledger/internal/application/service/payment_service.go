package service

import (
 "context"
 "crypto/sha256"
 "encoding/hex"
 "encoding/json"
 "log"
 "os"
 "strings"
 "time"

 "github.com/google/uuid"
 "github.com/shopspring/decimal"
 accountsv1 "github.com/tagoKoder/bank-contracts/gen/go/bank/accounts/v1"
 "github.com/tagoKoder/ledger/internal/application/uow"
 dm "github.com/tagoKoder/ledger/internal/domain/model"
 in "github.com/tagoKoder/ledger/internal/domain/port/in"
 out "github.com/tagoKoder/ledger/internal/domain/port/out"
 authctx "github.com/tagoKoder/ledger/internal/infra/security/context"
 "google.golang.org/grpc/codes"
 "google.golang.org/grpc/status"
 "google.golang.org/protobuf/types/known/wrapperspb"
)

type paymentService struct {
 uow uow.UnitOfWorkManager
 accounts out.AccountsGatewayPort
 audit out.AuditPort
}
func NewPaymentService(u uow.UnitOfWorkManager, accounts out.AccountsGatewayPort, audit out.AuditPort) *paymentService {
 return &paymentService{uow:u, accounts:accounts, audit:audit}
}

func scopedPaymentKey(customer uuid.UUID, key string) string {
 sum:=sha256.Sum256([]byte(customer.String()+"\x00"+key))
 return "pay:v2:"+hex.EncodeToString(sum[:])
}
func samePayment(p *dm.Payment, customer uuid.UUID, cmd in.PostPaymentCommand, amt decimal.Decimal) bool {
 return p != nil && p.ID != uuid.Nil && p.CustomerID != nil && *p.CustomerID == customer &&
  p.SourceAccount == cmd.SourceAccountID && p.DestAccount == cmd.DestinationAccount &&
  p.Currency == cmd.Currency && p.Amount.Equal(amt)
}
func (s *paymentService) PostPayment(ctx context.Context, cmd in.PostPaymentCommand) (*in.PostPaymentResult,error) {
 if os.Getenv("PAYMENT_EXECUTION_ENABLED")!="true" { return nil,status.Error(codes.FailedPrecondition,"payment execution not enabled") }
 actor:=authctx.ActorFrom(ctx)
 customer,err:=uuid.Parse(actor.CustomerID)
 if err!=nil || customer==uuid.Nil || actor.Subject=="" || !actor.MFA || authctx.AuthzDecision(ctx)!="ALLOW" {
  return nil,status.Error(codes.PermissionDenied,"forbidden")
 }
 amt,err:=decimal.NewFromString(cmd.Amount)
 if err!=nil || !amt.IsPositive() || !amt.Equal(amt.Round(2)) || amt.GreaterThan(decimal.NewFromInt(1000000000)) ||
  cmd.Currency!="USD" || cmd.SourceAccountID==uuid.Nil || cmd.DestinationAccount==uuid.Nil ||
  cmd.SourceAccountID==cmd.DestinationAccount || strings.TrimSpace(cmd.IdempotencyKey)=="" {
  return nil,status.Error(codes.InvalidArgument,"invalid transfer")
 }
 key:=scopedPaymentKey(customer,cmd.IdempotencyKey)
 id,jid:=uuid.New(),uuid.New()
 now:=time.Now().UTC()
 p:=&dm.Payment{ID:id,IdempotencyKey:key,SourceAccount:cmd.SourceAccountID,DestAccount:cmd.DestinationAccount,
  Amount:amt,Currency:cmd.Currency,Status:dm.PaymentPending,CustomerID:&customer,HoldID:&id,JournalID:&jid,
  CorrelationID:authctx.CorrelationID(ctx),CreatedAt:now,UpdatedAt:now}
 // Persist authorized intent BEFORE the first external side effect. The unique
 // scoped key serializes concurrent creation; compare the complete payload.
 err=s.uow.DoWrite(ctx,func(w uow.WriteRepos) error {
  if e:=w.Payments().CreatePending(ctx,p);e!=nil{return e}
  found,e:=w.Payments().FindByIdempotencyKey(ctx,key)
  if e!=nil{return e}
  if !samePayment(found,customer,cmd,amt){return status.Error(codes.AlreadyExists,"idempotency key conflicts with transfer")}
  id=found.ID
  return nil
 })
 if err!=nil{return nil,err}
 result,err:=s.process(ctx,id)
 if err!=nil {
  // The durable pending record remains. Do not release after an ambiguous
  // reserve/commit result; recovery retries the *same* hold identity.
  log.Print("PAYMENT_EXECUTION pending recovery")
  return &in.PostPaymentResult{PaymentID:id,Status:string(dm.PaymentPending)},nil
 }
 if result.Status==string(dm.PaymentFailed){return nil,status.Error(codes.FailedPrecondition,"transfer rejected")}
 return result,nil
}

// process serializes each payment with a DB row lock. The reserve RPC is bounded
// by its gateway timeout and idempotent across crashes/replicas.
func (s *paymentService) process(ctx context.Context,id uuid.UUID) (*in.PostPaymentResult,error) {
 var result *in.PostPaymentResult
 err:=s.uow.DoWrite(ctx,func(w uow.WriteRepos) error {
  p,e:=w.Payments().LockById(ctx,id)
  if e!=nil{return e}
  if p==nil || p.CustomerID==nil || p.HoldID==nil || *p.HoldID!=p.ID || p.JournalID==nil ||
   !strings.HasPrefix(p.IdempotencyKey,"pay:v2:") {return status.Error(codes.FailedPrecondition,"invalid payment state")}
  result=&in.PostPaymentResult{PaymentID:p.ID,Status:string(p.Status)}
  if p.Status!=dm.PaymentPending{return nil}
  now:=time.Now().UTC()
  reserveCtx:=out.WithServiceIdentity(authctx.WithIdempotencyKey(ctx,"payment:"+p.ID.String()+":reserve"))
  r,e:=s.accounts.ReserveHold(reserveCtx,&accountsv1.ReserveHoldRequest{
   Id:p.SourceAccount.String(),HoldId:p.ID.String(),IdempotencyKey:"payment:"+p.ID.String()+":reserve",
   Hold:&accountsv1.HoldRequest{Currency:p.Currency,Amount:p.Amount.StringFixed(2),
    Reason:wrapperspb.String("payment:"+p.DestAccount.String())},
  })
  if e!=nil {
   // ONLY this explicit business rejection from the Account transaction
   // means no hold was created. All other errors are ambiguous/retryable.
   if status.Code(e)==codes.FailedPrecondition && status.Convert(e).Message()=="TRANSFER_REJECTED" {
    if x:=w.Payments().UpdateStatus(ctx,id,string(dm.PaymentFailed));x!=nil{return x}
    if x:=w.Payments().InsertStep(ctx,&dm.PaymentStep{ID:uuid.New(),PaymentID:id,Step:"reserve_hold",State:"failed",DetailsJSON:"{}",AttemptedAt:now});x!=nil{return x}
    result.Status=string(dm.PaymentFailed)
    return nil
   }
   return e
  }
  if r==nil || !r.Ok{return status.Error(codes.Unavailable,"reservation unconfirmed")}
  src,dst:=p.SourceAccount.String(),p.DestAccount.String()
  jid:=*p.JournalID
  lines:=[]dm.EntryLine{
   {ID:uuid.New(),JournalID:jid,GLAccountID:dm.GLOutID,GLAccountCode:"GL_OUT",CounterpartyRef:&src,Debit:p.Amount,Credit:decimal.Zero},
   {ID:uuid.New(),JournalID:jid,GLAccountID:dm.GLInID,GLAccountCode:"GL_IN",CounterpartyRef:&dst,Debit:decimal.Zero,Credit:p.Amount},
  }
  if e=EnsureBalanced(lines);e!=nil{return e}
  if e=w.Journals().InsertJournal(ctx,&dm.JournalEntry{ID:jid,ExternalRef:"payment:"+id.String(),BookedAt:now,
   Status:dm.JournalPosted,Currency:p.Currency,CreatedBy:"customer:"+p.CustomerID.String(),Lines:lines});e!=nil{return e}
  for _,step:=range []string{"reserve_hold","post_ledger"} {
   if e=w.Payments().InsertStep(ctx,&dm.PaymentStep{ID:uuid.New(),PaymentID:id,Step:step,State:"ok",DetailsJSON:"{}",AttemptedAt:now});e!=nil{return e}
  }
  amt:=p.Amount.StringFixed(2)
  neg:=p.Amount.Neg().StringFixed(2)
  payload:=map[string]any{"event_id":"payment:"+id.String(),"payment_id":id.String(),"hold_id":id.String(),
   "source_account_id":src,"destination_account_id":dst,"currency":p.Currency,"amount":amt,"journal_id":jid.String(),
   "occurred_at":now.Format(time.RFC3339Nano),"postings":[]map[string]string{
    {"account_id":src,"d_ledger":neg,"d_available":"0.00","d_hold":neg},
    {"account_id":dst,"d_ledger":amt,"d_available":amt,"d_hold":"0.00"},
   }}
  data,e:=json.Marshal(payload)
  if e!=nil{return e}
  if e=w.Outbox().Insert(ctx,&dm.OutboxEvent{ID:uuid.New(),AggregateType:"payment",AggregateID:id,EventType:"ledger.posted",PayloadJSON:string(data),CreatedAt:now});e!=nil{return e}
  if e=w.Payments().UpdateStatus(ctx,id,string(dm.PaymentPosted));e!=nil{return e}
  result.Status=string(dm.PaymentPosted)
  return nil
 })
 if err!=nil{return nil,err}
 if result!=nil && result.Status==string(dm.PaymentPosted) {log.Print("PAYMENT_EXECUTION journal=POSTED")}
 return result,nil
}

// Recover authorized durable intents without storing/refreshing user tokens.
// Only the local Cedar deployment starts this worker.
func (s *paymentService) RunRecovery(ctx context.Context) {
 ticker:=time.NewTicker(5*time.Second)
 defer ticker.Stop()
 for {
  select {case <-ctx.Done(): return; case <-ticker.C:}
  var ids []uuid.UUID
  err:=s.uow.DoWrite(ctx,func(w uow.WriteRepos) error {var e error;ids,e=w.Payments().ListPending(ctx,20);return e})
  if err!=nil {log.Print("PAYMENT_RECOVERY scan failed");continue}
  for _,id:=range ids {
   if ctx.Err()!=nil{return}
   attempt,cancel:=context.WithTimeout(ctx,10*time.Second)
   _,e:=s.process(attempt,id)
   cancel()
   if e!=nil{
    log.Print("PAYMENT_RECOVERY retry pending")
    touch,done:=context.WithTimeout(ctx,2*time.Second)
    _=s.uow.DoWrite(touch,func(w uow.WriteRepos)error{return w.Payments().TouchPending(touch,id)})
    done()
   }
  }
 }
}

func (s *paymentService) GetPayment(ctx context.Context, paymentID uuid.UUID) (*in.GetPaymentResult, error) {
	var res *in.GetPaymentResult
	err := s.uow.DoRead(ctx, func(r uow.ReadRepos) error {
		p, err := r.Payments().FindById(ctx, paymentID)
		if err != nil {
			return err
		}
		if p == nil || p.CustomerID == nil || p.CustomerID.String() != authctx.ActorFrom(ctx).CustomerID || authctx.AuthzDecision(ctx) != "ALLOW" {
            return status.Error(codes.PermissionDenied, "forbidden")
        }
        steps, err := r.Payments().ListSteps(ctx, paymentID)
        if err != nil { return err }

		res = &in.GetPaymentResult{
			PaymentID:        paymentID,
			Status:           string(p.Status),
			IdempotencyKey:   p.IdempotencyKey,
			SourceAccountID:  p.SourceAccount,
			DestAccountID:    p.DestAccount,
			Currency:         p.Currency,
			Amount:           p.Amount.StringFixed(6),
			CreatedAtRFC3339: p.CreatedAt.UTC().Format(time.RFC3339Nano),
		}
		for _, s := range steps {
			res.Steps = append(res.Steps, in.PaymentStepView{
				Step: s.Step, State: s.State,
				DetailsJSON:        s.DetailsJSON,
				AttemptedAtRFC3339: s.AttemptedAt.UTC().Format(time.RFC3339Nano),
			})
		}
		return nil
	})
	return res, err
}

