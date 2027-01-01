-- SPDX-License-Identifier: Apache-2.0
-- One row per loss allowance RELEASED when a loan left the book (#9889). The provisioning rows say how
-- the allowance of a loan was built up; its release existed only as an outbox event, so "how much was
-- released in this period, and why" had no answer in the domain once the event is purged.
--
-- The row is written by a trigger on the outbox insert, not by the service: it is then in the same
-- transaction as the posting it describes, and a pod of the previous version leaves it as well while
-- this rolls out. Why the loan left is its terminal status, which never changes again.
--
-- Releases made before this table existed are recovered from the events still in the outbox (V30 keeps
-- no amount). Where an operator has purged them the release cannot be recovered; the report counts such
-- loans (ended, with an allowance, without a release) instead of guessing a date.
--
-- Rollback: export the table first if the outbox has been purged since, then DROP TRIGGER
-- record_loan_allowance_release ON lending_outbox, DROP FUNCTION record_loan_allowance_release(),
-- DROP TABLE loan_allowance_release and DROP INDEX idx_loan_provisioning_loan_as_of.

-- No release may be queued between the backfill and the trigger, and the foreign keys below lock the other
-- two tables. The service writes the three in different orders (a disbursement its loan first, a write-off
-- the outbox first), so no lock order is safe against all of it. Each attempt therefore gives up long before
-- the server's deadlock check (1 s by default) and releases what it holds, so the service goes on.
DO $$
BEGIN
    FOR attempt IN 1..150 LOOP
        BEGIN
            SET LOCAL lock_timeout = '200ms';
            LOCK TABLE loan, loan_provisioning, lending_outbox IN SHARE ROW EXCLUSIVE MODE;
            SET LOCAL lock_timeout = DEFAULT;
            RETURN;
        EXCEPTION WHEN lock_not_available THEN
            PERFORM pg_sleep(0.2);
        END;
    END LOOP;
    RAISE EXCEPTION 'The lending tables stayed busy; nothing was changed, start the service again'
        USING ERRCODE = 'lock_not_available';
END;
$$;

CREATE TABLE loan_allowance_release (
    -- The assessment whose allowance was released. The posting's reference carries it, so it is unique.
    provisioning_id UUID          PRIMARY KEY REFERENCES loan_provisioning (id) ON DELETE CASCADE,
    loan_id         UUID          NOT NULL UNIQUE REFERENCES loan (id) ON DELETE CASCADE,
    amount          NUMERIC(20,2) NOT NULL CHECK (amount > 0),
    currency        CHAR(3)       NOT NULL,
    released_on     DATE          NOT NULL,
    recorded_at     TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- The movement report reads the latest assessment of each loan before a date.
CREATE INDEX idx_loan_provisioning_loan_as_of ON loan_provisioning (loan_id, as_of DESC, created_at DESC, id DESC);

CREATE FUNCTION record_loan_allowance_release() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO loan_allowance_release (provisioning_id, loan_id, amount, currency, released_on)
    SELECT p.id, p.loan_id, -(e.body ->> 'amount')::numeric, e.body ->> 'currency', (e.body ->> 'accountingDate')::date
    FROM (SELECT NEW.payload::jsonb AS body) e
    JOIN loan_provisioning p ON e.body ->> 'reference' = 'loan:' || p.loan_id || ':allowance-release:' || p.id
    WHERE p.loan_id = NEW.aggregate_id
    -- The ledger collapses a repeated reference onto the first journal; so does this record.
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER record_loan_allowance_release
AFTER INSERT ON lending_outbox
FOR EACH ROW
WHEN (NEW.event_type = 'lending.allowance.posting' AND NEW.payload LIKE '%:allowance-release:%')
EXECUTE FUNCTION record_loan_allowance_release();

INSERT INTO loan_allowance_release (provisioning_id, loan_id, amount, currency, released_on, recorded_at)
SELECT p.id, p.loan_id, -(e.body ->> 'amount')::numeric, e.body ->> 'currency',
       (e.body ->> 'accountingDate')::date, e.created_at
FROM (
    SELECT aggregate_id, created_at, payload::jsonb AS body
    FROM lending_outbox
    WHERE event_type = 'lending.allowance.posting' AND payload LIKE '%:allowance-release:%'
) e
JOIN loan_provisioning p ON p.loan_id = e.aggregate_id
    AND e.body ->> 'reference' = 'loan:' || p.loan_id || ':allowance-release:' || p.id
ORDER BY e.created_at
ON CONFLICT DO NOTHING;

-- A voided ledger backfill (#10969) offsets the provisioning legs in the ledger itself and releases
-- nothing, so no release event exists. Since V43 the void leaves a row in loan_ledger_void and the report
-- reads it from there. Older voids left only this evidence event, whose day is the day they were posted.
INSERT INTO loan_allowance_release (provisioning_id, loan_id, amount, currency, released_on, recorded_at)
SELECT p.id, p.loan_id, p.expected_credit_loss, p.currency,
       ((e.payload::jsonb ->> 'occurredAt')::timestamptz AT TIME ZONE 'Europe/Prague')::date, e.created_at
FROM lending_outbox e
JOIN loan l ON l.id = e.aggregate_id AND l.status = 'UNWOUND'
JOIN LATERAL (
    SELECT * FROM loan_provisioning x WHERE x.loan_id = l.id
    ORDER BY x.as_of DESC, x.created_at DESC, x.id DESC LIMIT 1
) p ON p.expected_credit_loss > 0
WHERE e.event_type = 'credit.loan.transition' AND e.payload LIKE '%synthetic loan never paid out: voided%'
  AND NOT EXISTS (SELECT 1 FROM loan_ledger_void v WHERE v.loan_id = l.id)
ORDER BY e.created_at
ON CONFLICT DO NOTHING;
