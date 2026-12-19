-- #19423: record that a payment is being handed to the scheme BEFORE the call is made, so an attempt
-- that finds the marker never sends the same pacs.008 again.
--   scheme_dispatched_at     the claim, committed in its own transaction before the call. Cleared only
--                            when the gateway proves that nothing left.
--   scheme_verdict           the scheme's answer. ACCEPTED lets a later attempt finish the payment
--                            without another submission.
--   scheme_reason_code       the scheme's reason code for a rejection.
--   scheme_dispatch_tracked  TRUE when a release that writes this marker validated the payment. Only
--                            then does an empty scheme_dispatched_at mean "never sent".
-- No DEFAULT and no backfill: a row validated by an earlier release keeps NULL, which means "unknown
-- whether it was sent". It is never submitted automatically and is reported for reconciliation. This
-- also covers rows that an old pod validates while old and new pods run together.
-- Rollback: roll back the application and keep these additive columns. An earlier release ignores the
-- marker and can send a held payment again, so first resolve every row returned by
--   SELECT payment_id FROM sepa_payments WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL;
-- Only after that, and after exporting the columns:
--   DROP INDEX idx_sepa_validated_dispatch;
--   ALTER TABLE sepa_payments DROP CONSTRAINT sepa_scheme_verdict_known,
--   DROP CONSTRAINT sepa_sent_payment_not_failed, DROP COLUMN scheme_dispatched_at,
--   DROP COLUMN scheme_verdict, DROP COLUMN scheme_reason_code, DROP COLUMN scheme_dispatch_tracked;
-- Locking: nullable columns without a default are catalogue-only. The checks are added NOT VALID and
-- validated by V18.
SET LOCAL lock_timeout = '5s';

ALTER TABLE sepa_payments
    ADD COLUMN scheme_dispatched_at TIMESTAMPTZ,
    ADD COLUMN scheme_verdict VARCHAR(16),
    ADD COLUMN scheme_reason_code VARCHAR(35),
    ADD COLUMN scheme_dispatch_tracked BOOLEAN;

-- A CHECK accepts UNKNOWN, so the verdict is compared with IS NOT DISTINCT FROM / IS NULL throughout.
ALTER TABLE sepa_payments
    ADD CONSTRAINT sepa_scheme_verdict_known CHECK (
        scheme_verdict IS NULL
        OR (scheme_verdict IN ('ACCEPTED', 'REJECTED') AND scheme_dispatched_at IS NOT NULL)
    ) NOT VALID;

-- A payment that may have been sent cannot be reported as failed unless the scheme rejected it. The
-- application refuses this first; the constraint also stops a pod of an earlier release.
ALTER TABLE sepa_payments
    ADD CONSTRAINT sepa_sent_payment_not_failed CHECK (
        status NOT IN ('REJECTED', 'CANCELLED')
        OR scheme_dispatched_at IS NULL
        OR (status = 'REJECTED' AND scheme_verdict IS NOT DISTINCT FROM 'REJECTED')
    ) NOT VALID;

CREATE INDEX idx_sepa_validated_dispatch ON sepa_payments (scheme_dispatched_at, updated_at)
    WHERE status = 'VALIDATED';
