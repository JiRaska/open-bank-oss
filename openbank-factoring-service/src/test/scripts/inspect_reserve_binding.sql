-- SPDX-License-Identifier: Apache-2.0
-- Read only. Inspect the chart and the Factoring writer fence in one ledger snapshot.
-- Change the candidate constants only with a newly reviewed chart decision.
-- This query neither authorizes a posting nor decides the accounting-class mapping.
WITH candidate AS (
    SELECT '2210' AS code, 'a0000000-0000-0000-0000-000000002210'::uuid AS id
), expected(code, kind, expected_id) AS (
    VALUES ('1200', 'ASSET', 'a0000000-0000-0000-0000-000000001200'::uuid),
           ('4003', 'INCOME', 'a0000000-0000-0000-0000-000000004003'::uuid),
           ('2100', 'LIABILITY', 'a0000000-0000-0000-0000-000000000002'::uuid)
), chart AS (
    SELECT count(*) = 3 AND count(DISTINCT g.id) = 3 AS existing_accounts_match
    FROM expected e
    JOIN gl_accounts g ON g.id = e.expected_id AND g.code = e.code
    WHERE g.type = e.kind AND g.is_enabled AND g.is_leaf AND g.currency_code = 'CZK'
), reserve AS (
    SELECT CASE
        WHEN count(g.id) = 0 THEN 'ABSENT'
        WHEN count(g.id) <> 1 OR NOT bool_and(g.id = c.id AND g.code = c.code)
            THEN 'IDENTITY_CONFLICT'
        WHEN NOT bool_and(g.type = 'LIABILITY' AND g.is_leaf AND g.currency_code = 'CZK')
            THEN 'INVALID_CLASS'
        WHEN bool_or(g.is_enabled) THEN 'ENABLED_REVIEW_REQUIRED'
        ELSE 'STAGED_DISABLED'
    END AS candidate_state
    FROM candidate c
    LEFT JOIN gl_accounts g ON g.id = c.id OR g.code = c.code
), mapping AS (
    SELECT count(*) AS existing_class_bindings
    FROM accounting_class_gl_map m
    JOIN gl_accounts g ON g.id = m.gl_account_id
    JOIN candidate c ON g.id = c.id OR g.code = c.code
)
SELECT chart.existing_accounts_match, reserve.candidate_state, mapping.existing_class_bindings,
       to_regclass('ledger_factoring_posting_intents') IS NOT NULL AS intent_table_present
FROM chart CROSS JOIN reserve CROSS JOIN mapping;
