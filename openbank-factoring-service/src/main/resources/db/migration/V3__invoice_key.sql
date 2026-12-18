-- One invoice written in two ways ("INV-1", "inv 1") must not be financed twice.
-- The service computes invoice_key; this backfill is the same rule for the ASCII numbers stored so far.
-- A UNIQUE violation here means a real duplicate is already stored: resolve it by hand, do not skip it.
-- Rollback: stop the service, then ALTER TABLE factoring_receivables DROP COLUMN invoice_key; the previous
-- version cannot read CREDIT_NOTE, RECOURSE, RESERVE_RELEASE or RECOURSE_PENDING rows, so once one exists roll forward.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM factoring_receivables
               WHERE invoice_number ~ '[^ -~]' OR invoice_number !~ '[A-Za-z0-9]') THEN
        RAISE EXCEPTION 'A stored invoice number is outside the ASCII rule of this backfill; set its key by hand';
    END IF;
END $$;
ALTER TABLE factoring_receivables ADD COLUMN invoice_key VARCHAR(256);
UPDATE factoring_receivables SET invoice_key = array_to_string(ARRAY(
    SELECT token[1] FROM regexp_matches(upper(invoice_number), '([[:alpha:]]+|[[:digit:]]+)', 'g') AS token
), '-');
ALTER TABLE factoring_receivables ALTER COLUMN invoice_key SET NOT NULL;
ALTER TABLE factoring_receivables ADD CONSTRAINT factoring_receivable_invoice_key
    UNIQUE (seller_id, debtor_ico, invoice_key);
