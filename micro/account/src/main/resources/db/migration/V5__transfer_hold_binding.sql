-- Existing holds keep their historical representation. New transfer holds are bound
-- to a destination and a settlement journal. Do not modify previous migrations.
ALTER TABLE account_holds ADD COLUMN destination_account_id uuid REFERENCES accounts(id);
ALTER TABLE account_holds ADD COLUMN settlement_journal_id uuid;
ALTER TABLE account_holds ADD CONSTRAINT transfer_destination_distinct CHECK (destination_account_id IS NULL OR destination_account_id <> account_id);
ALTER TABLE account_holds ADD CONSTRAINT transfer_settlement_consistent CHECK
 (destination_account_id IS NULL OR ((status = 'settled') = (settlement_journal_id IS NOT NULL)));
CREATE INDEX idx_transfer_hold_destination_created ON account_holds(destination_account_id, created_at) WHERE destination_account_id IS NOT NULL;
CREATE INDEX idx_transfer_hold_source_created ON account_holds(account_id, created_at);

-- This local rollout is for the previously gated project (no payment history).
-- Never guess which legacy reservations/credits were applied.
DO $$
BEGIN
 IF EXISTS (SELECT 1 FROM account_holds) THEN
   RAISE EXCEPTION 'Reconcile legacy holds before enabling payment execution';
 END IF;
 IF EXISTS (
  SELECT 1 FROM account_balances b
  LEFT JOIN account_opening_bonus_grants g ON g.account_id=b.account_id
  WHERE b.hold<>0 OR b.ledger<>b.available OR
        (b.ledger<>0 AND (g.status IS DISTINCT FROM 'COMPLETED' OR g.journal_id IS NULL OR b.ledger<>g.amount))
 ) THEN
   RAISE EXCEPTION 'Reconcile existing balances/bonus grants before transfer rollout';
 END IF;
END $$;
CREATE TABLE ledger_bonus_settlements (
 journal_id uuid PRIMARY KEY,
 settled_at timestamptz NOT NULL DEFAULT now()
);
-- A completed historical $50 grant with exactly $50 in its previously
-- untouched account is already projected. Seed its journal deduplication key.
INSERT INTO ledger_bonus_settlements(journal_id)
SELECT g.journal_id::uuid FROM account_opening_bonus_grants g
JOIN account_balances b ON b.account_id=g.account_id
WHERE g.status='COMPLETED' AND b.ledger=g.amount AND b.available=g.amount AND b.hold=0;
