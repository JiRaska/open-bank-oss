-- One externally qualified journal. Billing posting time is not the accounting entry date.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
SET LOCAL lock_timeout = '2s';
SET LOCAL idle_in_transaction_session_timeout = '10s';
-- The producer relation is qualified by source_schema; an empty search path makes any miss fail.
SET LOCAL search_path = pg_catalog;

WITH scope AS (
    SELECT :'source_schema'::text AS source_schema, :'account_id'::uuid AS account_id, :'journal_id'::uuid AS journal_id,
           :'currency'::text AS currency, :'ledger_entry_date'::date AS entry_date,
           :'window_from'::date AS window_from, :'window_to'::date AS window_to
),
bounded AS MATERIALIZED (
    SELECT to_jsonb(f)::text AS original_record, f.id, f.account_id, f.currency, f.journal_id, f.idempotency_key, f.fee_name,
           f.charged_amount, f.posting_status, f.waived, f.reversal_journal_id
    FROM :"source_schema".assessed_fee f CROSS JOIN scope s
    WHERE f.account_id = s.account_id::text AND f.currency = s.currency
      AND f.journal_id = s.journal_id AND s.entry_date BETWEEN s.window_from AND s.window_to
    LIMIT 2
),
receipts AS (
    SELECT journal_id, original_record, jsonb_build_object(
        'id', id, 'accountId', account_id, 'currency', currency, 'journalId', journal_id,
        'idempotencyKey', idempotency_key, 'feeName', fee_name, 'chargedAmount', charged_amount,
        'postingStatus', posting_status::text, 'waived', waived, 'reversalJournalId', reversal_journal_id
    ) AS facts
    FROM bounded
),
result AS (
    SELECT count(*) AS matches, jsonb_agg(original_record ORDER BY original_record) AS original_records,
           jsonb_agg(jsonb_build_object(
        'journalId', journal_id, 'producer', 'billing', 'facts', facts,
        'sourceDigest', encode(sha256(convert_to(facts::text, 'UTF8')), 'hex')
    )) AS receipts
    FROM receipts
)
SELECT CASE
    WHEN NOT (s.entry_date BETWEEN s.window_from AND s.window_to)
        THEN jsonb_build_object('status', 'INCOMPLETE_WINDOW')
    WHEN r.matches = 0 THEN jsonb_build_object('status', 'INCOMPLETE_MISSING')
    WHEN r.matches > 1 THEN jsonb_build_object('status', 'INCOMPLETE_AMBIGUOUS')
    ELSE jsonb_build_object(
        'status', 'PAIR_EXTRACTED',
        'originalRecord', r.original_records ->> 0,
        'projectionDocument', jsonb_build_object(
            'status', 'RECEIPT_EXTRACTED', 'producerReceipts', r.receipts
        )::text
    )
END
FROM result r CROSS JOIN scope s;

COMMIT;
