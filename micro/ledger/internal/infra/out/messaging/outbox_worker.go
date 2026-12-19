// micro\ledger\internal\infra\out\messaging\outbox_worker.go
package messaging

import (
	"context"
	"log"
	"time"

	"github.com/google/uuid"
	"github.com/tagoKoder/ledger/internal/application/uow"
	out "github.com/tagoKoder/ledger/internal/domain/port/out"
)

type OutboxWorker struct {
	uow       uow.UnitOfWorkManager
	publisher out.EventPublisherPort
	batchSize int
	pollEvery time.Duration
	quit      chan struct{}
}

func NewOutboxWorker(uow uow.UnitOfWorkManager, pub out.EventPublisherPort, batchSize int, pollEvery time.Duration) *OutboxWorker {
	return &OutboxWorker{
		uow: uow, publisher: pub,
		batchSize: batchSize, pollEvery: pollEvery,
		quit: make(chan struct{}),
	}
}

func (w *OutboxWorker) Start() {
	log.Print("LEDGER_OUTBOX stage=started")
	go func() {
		backoff := 200 * time.Millisecond
		for {
			select {
			case <-w.quit:
				return
			default:
			}

			// 1) Claim on the primary/write connection (SELECT FOR UPDATE + UPDATE).
			var events []outboxEventView
			err := w.uow.DoWrite(context.Background(), func(r uow.WriteRepos) error {
				es, err := r.Outbox().FetchNextUnpublished(context.Background(), w.batchSize)
				if err != nil {
					return err
				}
				for _, e := range es {
					events = append(events, outboxEventView{
						ID: e.ID, EventType: e.EventType, AggregateID: e.AggregateID, PayloadJSON: e.PayloadJSON,
					})
				}
				return nil
			})
			if err != nil {
				log.Printf("LEDGER_OUTBOX stage=claim_failed errorType=%T",err)
				time.Sleep(backoff)
				if backoff < 3*time.Second {
					backoff *= 2
				}
				continue
			}
			if len(events) == 0 {
				backoff = 200 * time.Millisecond
				time.Sleep(w.pollEvery)
				continue
			}

			// 2) Publish outside TX
			var okIDs []uuid.UUID
			for _, e := range events {
				topic := e.EventType // mapping simple
				log.Printf("LEDGER_OUTBOX stage=publish_attempt outbox=%s aggregate=%s",e.ID,e.AggregateID)
				if err := w.publisher.Publish(context.Background(), topic, e.AggregateID.String(), []byte(e.PayloadJSON)); err != nil {
					log.Printf("LEDGER_OUTBOX stage=publish_failed outbox=%s aggregate=%s errorType=%T",e.ID,e.AggregateID,err)
					// si falla, cortamos (se reintentará luego)
					break
				}
				log.Printf("LEDGER_OUTBOX stage=publish_accepted outbox=%s aggregate=%s",e.ID,e.AggregateID)
				 okIDs = append(okIDs, e.ID)
			}
			if len(okIDs) == 0 {
				time.Sleep(backoff)
				if backoff < 3*time.Second {
					backoff *= 2
				}
				continue
			}

			// 3) MarkPublished (write tx)
			err = w.uow.DoWrite(context.Background(), func(wr uow.WriteRepos) error {
				return wr.Outbox().MarkPublished(context.Background(), okIDs)
			})
			if err != nil {
				time.Sleep(backoff)
				if backoff < 3*time.Second {
					backoff *= 2
				}
				continue
			}

			log.Printf("LEDGER_OUTBOX stage=marked_published count=%d",len(okIDs))
			backoff = 200 * time.Millisecond
			time.Sleep(50 * time.Millisecond)
		}
	}()
}

func (w *OutboxWorker) Stop() { close(w.quit) }

type outboxEventView struct {
	ID          uuid.UUID
	EventType   string
	AggregateID uuid.UUID
	PayloadJSON string
}
