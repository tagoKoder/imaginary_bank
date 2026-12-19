package com.tagokoder.account.infra.in.sqs;

import java.math.BigDecimal;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tagokoder.account.application.service.PaymentTransferStore;
import com.tagokoder.account.infra.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;

@Service
@ConditionalOnProperty(prefix="messaging.sqs",name="enabled",havingValue="true",matchIfMissing=false)
public class LedgerPostedConsumer {
    private static final Logger log=LoggerFactory.getLogger(LedgerPostedConsumer.class);
    private final SqsClient sqs;
    private final AppProps props;
    private final JdbcTemplate db;
    private final PaymentTransferStore transfers;
    private final TransactionTemplate tx;
    private final ObjectMapper om=new ObjectMapper();
    private long lastHeartbeat;

    public LedgerPostedConsumer(SqsClient sqs, AppProps props, JdbcTemplate db,
            PaymentTransferStore transfers, PlatformTransactionManager manager) {
        this.sqs=sqs; this.props=props; this.db=db; this.transfers=transfers;
        this.tx=new TransactionTemplate(manager);
        log.info("LEDGER_CONSUMER stage=initialized");
    }

    @Scheduled(fixedDelayString="2000")
    public void poll() {
        software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse resp;
        try {
            resp=sqs.receiveMessage(r->r.queueUrl(props.aws().ledgerEventsQueueUrl())
                .waitTimeSeconds(20).maxNumberOfMessages(10));
        } catch(Exception ex) {
            log.warn("LEDGER_CONSUMER stage=receive_failed errorType={}",ex.getClass().getSimpleName());
            return;
        }
        long now=System.currentTimeMillis();
        if(!resp.messages().isEmpty() || now-lastHeartbeat>=60000) {
            log.info("LEDGER_CONSUMER stage=poll_ok count={}",resp.messages().size());
            lastHeartbeat=now;
        }
        for(var m:resp.messages()) {
            String stage="envelope";
            String journalRef="-";
            try {
                JsonNode event=unwrap(m.body());
                if(!"ledger-payments".equals(required(event,"source")) || !"ledger.posted".equals(required(event,"detail-type")))
                    throw new IllegalArgumentException("Unexpected event envelope");
                JsonNode detail=event.get("detail");
                if(detail==null) throw new IllegalArgumentException("Missing detail");
                if(detail.isTextual()) detail=om.readTree(detail.asText());
                final JsonNode d=detail;
                UUID journal=UUID.fromString(required(d,"journal_id"));
                journalRef=journal.toString();
                final String eventId=d.hasNonNull("event_id")?required(d,"event_id"):required(event,"id");
                if(eventId.length()>128) throw new IllegalArgumentException("Invalid event identity");
                log.info("LEDGER_EVENT stage=received journal={}",journalRef);
                stage="transaction";
                String outcome=tx.execute(ignored->process(d,eventId));
                log.info("LEDGER_EVENT stage=committed journal={} outcome={}",journalRef,outcome);
                stage="ack";
                sqs.deleteMessage(r->r.queueUrl(props.aws().ledgerEventsQueueUrl()).receiptHandle(m.receiptHandle()));
                log.info("LEDGER_EVENT stage=acknowledged journal={}",journalRef);
            } catch(Exception ex) {
                log.warn("LEDGER_EVENT stage={} outcome=retry journal={} errorType={}",stage,journalRef,ex.getClass().getSimpleName());
            }
        }
    }

    private String process(JsonNode d,String eventId) {
        int inserted=db.update("""
            INSERT INTO inbox_events(event_id,event_type,status) VALUES (?,'ledger.posted','received')
            ON CONFLICT(event_id) DO NOTHING
            """,eventId);
        if(inserted==0) {
            String state=db.queryForObject("SELECT status FROM inbox_events WHERE event_id=? FOR UPDATE",String.class,eventId);
            if("processed".equals(state)) return "duplicate_event";
            // Legacy unprocessed inbox rows can be retried under the same row lock.
        }
        String outcome;
        if(d.has("payment_id")) {
            UUID payment=UUID.fromString(required(d,"payment_id"));
            if(!eventId.equals("payment:"+payment) || !payment.equals(UUID.fromString(required(d,"hold_id"))))
                throw new IllegalArgumentException("Invalid payment event binding");
            var transfer=new PaymentTransferStore.Transfer(UUID.fromString(required(d,"source_account_id")),
                UUID.fromString(required(d,"destination_account_id")),payment,required(d,"currency"),
                new BigDecimal(required(d,"amount")));
            transfers.settle(transfer,UUID.fromString(required(d,"journal_id")));
            outcome="payment_settled_or_replayed";
        } else {
            // Preserve the existing registration-bonus contract, but do not
            // accept arbitrary deltas from a non-payment event.
            if(!"registration_bonus".equals(required(d,"reason")) || !"USD".equals(required(d,"currency")) ||
                !required(d,"external_ref").startsWith("act:"))
                throw new IllegalArgumentException("Unsupported non-payment event");
            JsonNode postings=d.get("postings");
            if(postings==null || !postings.isArray() || postings.size()!=1) throw new IllegalArgumentException("Invalid bonus postings");
            JsonNode p=postings.get(0);
            UUID account=UUID.fromString(required(p,"account_id"));
            BigDecimal amount=new BigDecimal(required(p,"d_ledger"));
            if(amount.compareTo(new BigDecimal("50.00"))!=0 || amount.compareTo(new BigDecimal(required(p,"d_available")))!=0 ||
                new BigDecimal(required(p,"d_hold")).signum()!=0) throw new IllegalArgumentException("Invalid bonus amount");
            UUID journal=UUID.fromString(required(d,"journal_id"));
            // Claim must refer to a known onboarding grant for this account.
            Integer matching=db.queryForObject("""
                SELECT count(*) FROM account_opening_bonus_grants
                WHERE account_id=? AND amount=50 AND currency='USD'
                AND status='COMPLETED' AND journal_id=?
                """,Integer.class,account,journal.toString());
            if(matching!=1) {
                log.warn("BONUS_PROJECTION stage=grant_not_ready journal={}",journal);
                throw new IllegalStateException("Unmatched or pending bonus grant");
            }
            // New deliveries have stable event IDs; also dedupe a producer retry
            // for legacy bonus events by journal. Existing balances are not replayed.
            int claimed=db.update("INSERT INTO ledger_bonus_settlements(journal_id) VALUES (?) ON CONFLICT DO NOTHING",journal);
            if(claimed==1 && db.update("UPDATE account_balances SET ledger=ledger+?,available=available+? WHERE account_id=?",
                amount,amount,account)!=1) throw new IllegalStateException("Bonus balance missing");
            outcome=claimed==1?"bonus_applied":"duplicate_journal";
        }
        if(db.update("UPDATE inbox_events SET status='processed',processed_at=now(),error=NULL WHERE event_id=?",eventId)!=1)
            throw new IllegalStateException("Inbox state missing");
        return outcome;
    }

    private JsonNode unwrap(String body) throws Exception {
        JsonNode root=om.readTree(body);
        if(root.has("Type") && root.has("Message")) return om.readTree(root.get("Message").asText());
        return root;
    }
    private static String required(JsonNode n,String field) {
        JsonNode value=n.get(field);
        if(value==null || !value.isTextual() || value.asText().isBlank()) throw new IllegalArgumentException("Invalid event field");
        return value.asText();
    }
}
