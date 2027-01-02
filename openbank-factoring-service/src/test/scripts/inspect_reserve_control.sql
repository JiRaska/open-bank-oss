-- SPDX-License-Identifier: Apache-2.0
-- Read only. Historical diagnostic for issue #20341 on synthetic fixtures.
-- Keep earlier and opposite entries visible. This is gross evidence, not a correcting journal.
-- Include the entry date in the idempotency join because entries are date-partitioned.
WITH scoped AS (
    SELECT j.id, j.entry_date, l.side, l.amount, l.currency_code,
           g.code IN ('2100', '2101', '2102', '2103') AND l.sub_account_id IS NULL AS missing_customer
    FROM journal_entries j
    JOIN journal_lines l ON l.journal_id = j.id
    JOIN gl_accounts g ON g.id = l.gl_account_id
    WHERE j.synthetic AND j.status = 'POSTED'
      AND EXISTS (
          SELECT 1 FROM ledger_idempotency k
          WHERE k.journal_id = j.id AND k.journal_entry_date = j.entry_date
            AND k.idempotency_key LIKE 'factoring:%'
      )
)
SELECT s.entry_date, a.status AS accounting_day, s.currency_code,
       count(DISTINCT s.id) AS journals,
       count(DISTINCT s.id) FILTER (WHERE s.missing_customer) AS affected_journals,
       count(*) FILTER (WHERE s.missing_customer) AS missing_legs,
       coalesce(sum(s.amount) FILTER (WHERE s.missing_customer AND s.side = 'C'), 0) AS credits,
       coalesce(sum(s.amount) FILTER (WHERE s.missing_customer AND s.side = 'D'), 0) AS debits,
       coalesce(sum(CASE WHEN s.side = 'C' THEN s.amount ELSE -s.amount END)
                FILTER (WHERE s.missing_customer), 0) AS credit_minus_debit
FROM scoped s
LEFT JOIN ledger_accounting_day a ON a.business_date = s.entry_date
GROUP BY s.entry_date, a.status, s.currency_code
ORDER BY s.entry_date, s.currency_code;
