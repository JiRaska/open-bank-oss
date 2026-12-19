-- SPDX-License-Identifier: Apache-2.0
-- Owner-only evidence for one historical journal in the attached Ledger view.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
SET LOCAL lock_timeout = '2s';
SET LOCAL idle_in_transaction_session_timeout = '10s';
-- Every relation below is schema-qualified; an empty search_path makes a missed one fail loudly.
SET LOCAL search_path = pg_catalog;

WITH scope AS (
    SELECT :'ledger_schema'::text AS ledger_schema, :'journal_id'::uuid AS journal_id, :'ledger_entry_date'::date AS entry_date,
           :'account_id'::uuid AS account_id, :'currency'::text AS currency
),
journal_matches AS MATERIALIZED (
    SELECT j.id, j.transaction_id, j.entry_date, j.value_date, j.status, j.synthetic,
           j.branch_book_id, j.reversal_of, j.origin_kind, j.origin_record_id,
           j.origin_submitter, j.origin_reversal_of_transaction_id
    FROM :"ledger_schema".journal_entries j CROSS JOIN scope s
    WHERE j.id = s.journal_id
    LIMIT 2
),
journal_count AS (
    SELECT count(*) AS matches FROM journal_matches
),
exact_journal AS MATERIALIZED (
    SELECT j.* FROM journal_matches j CROSS JOIN journal_count n CROSS JOIN scope s
    WHERE n.matches = 1 AND j.entry_date = s.entry_date
),
bounded_lines AS MATERIALIZED (
    SELECT l.id, l.sequence, l.gl_account_id, g.code AS gl_code, g.type AS gl_type,
           g.currency_code AS gl_currency, l.sub_account_id, l.side, l.currency_code,
           l.amount, l.base_currency, l.base_amount, l.fx_rate
    FROM :"ledger_schema".journal_lines l JOIN exact_journal j ON l.journal_id = j.id
    LEFT JOIN :"ledger_schema".gl_accounts g ON g.id = l.gl_account_id
    LIMIT 33
),
line_evidence AS (
    SELECT count(*) AS matches, count(DISTINCT l.sequence) AS distinct_sequences,
           count(*) FILTER (WHERE l.gl_code IS NULL OR l.gl_currency <> l.base_currency) AS invalid_gl,
           count(l.sub_account_id) AS customer_legs,
           count(*) FILTER (WHERE l.sub_account_id = s.account_id) AS expected_customer_legs,
           coalesce(bool_or(
               l.currency_code <> s.currency OR l.base_currency <> s.currency
               OR l.fx_rate IS NOT NULL OR l.amount <> l.base_amount
           ), false) AS unsupported_fx,
           sum(CASE l.side WHEN 'D' THEN -l.base_amount WHEN 'C' THEN l.base_amount END) AS net_base_amount,
           jsonb_agg(jsonb_build_object(
               'id', l.id, 'sequence', l.sequence, 'glAccountId', l.gl_account_id,
               'glCode', l.gl_code, 'glType', l.gl_type, 'glCurrency', l.gl_currency,
               'subAccountId', l.sub_account_id, 'side', l.side,
               'currencyCode', l.currency_code, 'amount', l.amount,
               'baseCurrencyCode', l.base_currency, 'baseAmount', l.base_amount, 'fxRate', l.fx_rate
           ) ORDER BY l.sequence, l.id) AS lines
    FROM bounded_lines l CROSS JOIN scope s
),
-- Two lookups instead of one OR, so the journal link can use the reversal_of index. The
-- transaction link has no index and deliberately scans every partition: a reversal recorded
-- under a different entry date must still be found. If that scan exceeds statement_timeout the
-- script errors (ON_ERROR_STOP) and emits nothing, so a slow database fails closed.
-- Each branch carries the physical row key (id, entry_date) and both link flags, so UNION
-- counts a row matching both links once and never re-reads a different row sharing its id.
incoming_rows AS MATERIALIZED (
    (SELECT r.id, r.entry_date, true AS journal_link,
            coalesce(r.origin_reversal_of_transaction_id = j.transaction_id, false) AS transaction_link
     FROM :"ledger_schema".journal_entries r JOIN exact_journal j ON r.reversal_of = j.id LIMIT 2)
    UNION
    (SELECT r.id, r.entry_date, coalesce(r.reversal_of = j.id, false) AS journal_link, true AS transaction_link
     FROM :"ledger_schema".journal_entries r JOIN exact_journal j
         ON r.origin_reversal_of_transaction_id = j.transaction_id LIMIT 2)
),
incoming_matches AS MATERIALIZED (
    SELECT journal_link, transaction_link FROM incoming_rows ORDER BY id, entry_date LIMIT 2
),
incoming_count AS (
    SELECT count(*) AS matches, count(*) FILTER (WHERE journal_link) AS journal_matches,
           count(*) FILTER (WHERE transaction_link) AS transaction_matches
    FROM incoming_matches
)
SELECT CASE
    WHEN s.currency !~ '^[A-Z]{3}$' THEN jsonb_build_object('status', 'INCOMPLETE_POCKET_SCOPE')
    WHEN n.matches = 0 THEN jsonb_build_object('status', 'INCOMPLETE_MISSING_JOURNAL')
    WHEN n.matches > 1 THEN jsonb_build_object('status', 'INCOMPLETE_AMBIGUOUS_JOURNAL')
    WHEN j.id IS NULL THEN jsonb_build_object('status', 'INCOMPLETE_ENTRY_DATE_MISMATCH')
    WHEN l.matches < 2 OR l.matches > 32 OR l.invalid_gl > 0 OR l.matches <> l.distinct_sequences
        THEN jsonb_build_object('status', 'INCOMPLETE_JOURNAL_LINES')
    WHEN l.customer_legs <> 1 OR l.expected_customer_legs <> 1
        THEN jsonb_build_object('status', 'INCOMPLETE_POCKET_SCOPE')
    ELSE jsonb_build_object(
        'status', 'LEDGER_EVIDENCE_CAPTURED',
        'coverage', 'ATTACHED_LEDGER_VIEW_ONLY',
        'assessment', CASE
            WHEN j.reversal_of IS NOT NULL OR j.origin_reversal_of_transaction_id IS NOT NULL OR r.matches > 0
                THEN 'EXCLUDED_REVERSAL'
            WHEN l.unsupported_fx THEN 'EXCLUDED_FX'
            WHEN l.net_base_amount <> 0 THEN 'EXCLUDED_UNBALANCED'
            WHEN j.status <> 'POSTED' OR j.synthetic OR j.branch_book_id IS NOT NULL THEN 'EXCLUDED_JOURNAL_STATE'
            WHEN j.origin_kind IS NULL THEN 'ORIGIN_REVIEW'
            ELSE 'OWNER_REVIEW_REQUIRED'
        END,
        'databaseView', pg_current_snapshot()::text,
        'ledgerSchema', s.ledger_schema,
        'observedAt', statement_timestamp(),
        'accountId', s.account_id, 'currency', s.currency,
        'journal', jsonb_build_object(
            'id', j.id, 'transactionId', j.transaction_id, 'entryDate', j.entry_date,
            'valueDate', j.value_date, 'status', j.status, 'synthetic', j.synthetic,
            'branchBookId', j.branch_book_id, 'reversalOfJournalId', j.reversal_of,
            'origin', CASE WHEN j.origin_kind IS NULL THEN NULL ELSE jsonb_build_object(
                'kind', j.origin_kind, 'sourceRecordId', j.origin_record_id, 'submitter', j.origin_submitter,
                'reversalOfTransactionId', j.origin_reversal_of_transaction_id
            ) END,
            'lines', l.lines
        ),
        'incomingReversals', jsonb_build_object(
            'observedCountLowerBound', r.matches, 'journalLinkCountLowerBound', r.journal_matches,
            'transactionLinkCountLowerBound', r.transaction_matches, 'mayHaveMore', r.matches = 2
        )
    )
END
FROM scope s CROSS JOIN journal_count n CROSS JOIN line_evidence l CROSS JOIN incoming_count r
LEFT JOIN exact_journal j ON true;

COMMIT;
