package com.tagokoder.account.application.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.grpc.Status;

/**
 * Idempotent Account-side transfer reservation and settlement.
 * Lock both accounts in canonical DB order, then their limits, then balances.
 * Only authenticated Ledger M2M can reserve; only the Ledger event consumer settles.
 */
@Service
public class PaymentTransferStore {
    private final JdbcTemplate db;
    public PaymentTransferStore(JdbcTemplate db) { this.db = db; }

    public record Transfer(UUID source, UUID destination, UUID hold, String currency, BigDecimal amount) {}
    private record AccountRow(UUID id, String currency, String status) {}
    private record HoldRow(UUID destination, String currency, BigDecimal amount, String status, UUID journal, String key) {}

    public static Transfer fromReserve(UUID source, UUID hold, String currency, BigDecimal amount, String reason, String key) {
        if (reason == null || !reason.startsWith("payment:") || !("payment:" + hold + ":reserve").equals(key)) {
            throw new IllegalArgumentException("Invalid transfer binding");
        }
        String raw = reason.substring("payment:".length());
        UUID destination = UUID.fromString(raw);
        if (!destination.toString().equals(raw)) throw new IllegalArgumentException("Invalid destination");
        return checked(new Transfer(source, destination, hold, currency, amount));
    }
    public static Transfer checked(Transfer t) {
        if (t.source() == null || t.destination() == null || t.hold() == null || t.source().equals(t.destination())
            || !"USD".equals(t.currency()) || t.amount() == null || t.amount().signum() <= 0
            || t.amount().compareTo(new BigDecimal("1000000000.00")) > 0) {
            throw new IllegalArgumentException("Invalid transfer");
        }
        return new Transfer(t.source(), t.destination(), t.hold(), t.currency(), t.amount().setScale(2, RoundingMode.UNNECESSARY));
    }

    private java.util.List<AccountRow> lockAccounts(Transfer t) {
        return db.query("SELECT id,currency,status FROM accounts WHERE id IN (?,?) ORDER BY id FOR UPDATE",
            (r,n) -> new AccountRow(r.getObject("id",UUID.class),r.getString("currency"),r.getString("status")),
            t.source(),t.destination());
    }
    private HoldRow findHold(Transfer t) {
        var rows = db.query("""
            SELECT destination_account_id,currency,amount,status,settlement_journal_id,idempotency_key
            FROM account_holds WHERE account_id=? AND hold_id=? FOR UPDATE
            """, (r,n)->new HoldRow(r.getObject(1,UUID.class),r.getString(2),r.getBigDecimal(3),r.getString(4),
                r.getObject(5,UUID.class),r.getString(6)),t.source(),t.hold());
        return rows.isEmpty()?null:rows.get(0);
    }
    private static String reserveKey(Transfer t) { return "payment:"+t.hold()+":reserve"; }
    private static void match(Transfer t, HoldRow row) {
        if (!t.destination().equals(row.destination()) || !t.currency().equals(row.currency())
            || t.amount().compareTo(row.amount())!=0 || !reserveKey(t).equals(row.key())) {
            throw new IllegalStateException("Transfer reservation conflict");
        }
    }
    private static RuntimeException rejected() {
        return Status.FAILED_PRECONDITION.withDescription("TRANSFER_REJECTED").asRuntimeException();
    }
    private BigDecimal currentHold(UUID source) {
        return db.queryForObject("SELECT hold FROM account_balances WHERE account_id=?",BigDecimal.class,source);
    }
    private void checkLimit(UUID account, String column, String holdColumn, BigDecimal amount) {
        // Both names are internal constants selected by the caller below.
        var limits = db.query("SELECT "+column+" FROM account_limits WHERE account_id=? FOR UPDATE",
            (r,n)->r.getBigDecimal(1),account);
        if (limits.isEmpty()) throw new IllegalStateException("Account limits missing");
        if (limits.get(0).signum()==0) return;
        BigDecimal used = db.queryForObject("SELECT COALESCE(SUM(amount),0) FROM account_holds WHERE "+holdColumn+
            "=? AND status IN ('reserved','settled') AND created_at >= (date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')",
            BigDecimal.class,account);
        if (used.add(amount).compareTo(limits.get(0))>0) throw rejected();
    }

    @Transactional
    public BigDecimal reserve(Transfer input) {
        Transfer t=checked(input);
        var accounts=lockAccounts(t);
        HoldRow prior=findHold(t);
        if (prior!=null) {
            match(t,prior);
            if ("reserved".equals(prior.status()) || "settled".equals(prior.status())) return currentHold(t.source());
            throw new IllegalStateException("Transfer reservation is not reusable");
        }
        if (accounts.size()!=2 || accounts.stream().anyMatch(a->!"active".equals(a.status()) || !t.currency().equals(a.currency()))) throw rejected();
        // Locks on the account rows serialize all incoming/outgoing transfer reservations.
        // Lock limit rows in the same account order to coordinate concurrent limit changes.
        db.query("SELECT account_id FROM account_limits WHERE account_id IN (?,?) ORDER BY account_id FOR UPDATE",
            (r,n)->r.getObject(1,UUID.class),t.source(),t.destination());
        checkLimit(t.source(),"daily_out","account_id",t.amount());
        checkLimit(t.destination(),"daily_in","destination_account_id",t.amount());
        if (db.queryForObject("SELECT count(*) FROM account_balances WHERE account_id IN (?,?)",Integer.class,t.source(),t.destination())!=2) throw rejected();
        int changed=db.update("""
            UPDATE account_balances SET available=available-?,hold=hold+?
            WHERE account_id=? AND available>=? AND ledger=available+hold AND hold>=0
            """,t.amount(),t.amount(),t.source(),t.amount());
        if(changed!=1) throw rejected();
        db.update("""
            INSERT INTO account_holds(account_id,hold_id,destination_account_id,currency,amount,status,idempotency_key)
            VALUES (?,?,?,?,?,'reserved',?)
            """,t.source(),t.hold(),t.destination(),t.currency(),t.amount(),reserveKey(t));
        return currentHold(t.source());
    }

    @Transactional
    public void settle(Transfer input, UUID journal) {
        Transfer t=checked(input);
        if(journal==null) throw new IllegalArgumentException("Missing journal");
        if(lockAccounts(t).size()!=2) throw new IllegalStateException("Transfer account missing");
        HoldRow row=findHold(t);
        if(row==null) throw new IllegalStateException("Transfer hold missing");
        match(t,row);
        if("settled".equals(row.status())) {
            if(!journal.equals(row.journal())) throw new IllegalStateException("Settlement journal conflict");
            return;
        }
        if(!"reserved".equals(row.status())) throw new IllegalStateException("Invalid hold state");
        int debited=db.update("""
            UPDATE account_balances SET ledger=ledger-?,hold=hold-?
            WHERE account_id=? AND ledger>=? AND hold>=? AND ledger=available+hold AND available>=0
            """,t.amount(),t.amount(),t.source(),t.amount(),t.amount());
        int credited=db.update("UPDATE account_balances SET ledger=ledger+?,available=available+? WHERE account_id=? AND ledger=available+hold AND available>=0 AND hold>=0",
            t.amount(),t.amount(),t.destination());
        if(debited!=1 || credited!=1) throw new IllegalStateException("Settlement balance invariant");
        if(db.update("""
            UPDATE account_holds SET status='settled',settlement_journal_id=?,updated_at=now()
            WHERE account_id=? AND hold_id=? AND status='reserved'
            """,journal,t.source(),t.hold())!=1) throw new IllegalStateException("Settlement state conflict");
    }
}
