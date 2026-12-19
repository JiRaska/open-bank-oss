-- SPDX-License-Identifier: Apache-2.0
-- Optional Ledger owner observation. No archive coverage is asserted.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
SET LOCAL lock_timeout = '2s';
SET LOCAL idle_in_transaction_session_timeout = '10s';
SET LOCAL search_path = pg_catalog;

WITH scope AS (
    SELECT :'ledger_schema'::text AS schema_name, :'entry_date'::date AS entry_date,
           :'reversal_through'::date AS reversal_through
),
parent AS (
    SELECT c.oid, n.oid AS namespace_id FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN scope s
    WHERE n.nspname = s.schema_name AND c.relname = 'journal_entries' AND c.relkind = 'p'
          AND s.entry_date <= s.reversal_through
),
years AS (
    SELECT generate_series(extract(year FROM s.entry_date)::integer,
                           extract(year FROM s.reversal_through)::integer) AS year
    FROM scope s CROSS JOIN parent
),
children AS MATERIALIZED (
    SELECT c.relkind::text AS kind, i.inhdetachpending AS detach_pending,
           pg_catalog.pg_get_expr(c.relpartbound, c.oid) AS bound
    FROM parent p JOIN pg_catalog.pg_inherits i ON i.inhparent = p.oid
    JOIN pg_catalog.pg_class c ON c.oid = i.inhrelid
    ORDER BY bound
    LIMIT 257
),
audit_rows AS MATERIALIZED (
    SELECT y.year, records.id, records.action, records.dry_run, records.executed_at
    FROM years y
    CROSS JOIN LATERAL (
        SELECT a.id, a.action, a.dry_run, a.executed_at
        FROM :"ledger_schema".partition_lifecycle_audit a
        WHERE a.parent_table = 'journal_entries' AND a.partition_name = 'journal_entries_' || y.year
        ORDER BY a.executed_at DESC, a.id
        LIMIT 33
    ) records
)
SELECT jsonb_build_object(
    'entryDate', s.entry_date, 'reversalThrough', s.reversal_through,
    'databaseView', pg_current_snapshot()::text,
    'ledgerSchema', s.schema_name,
    'childrenMayBeTruncated', (SELECT count(*) = 257 FROM children),
    'children', coalesce((SELECT jsonb_agg(jsonb_build_object(
        'kind', kind, 'bound', bound, 'detachPending', detach_pending
    ) ORDER BY bound) FROM children), '[]'::jsonb),
    'candidateTables', coalesce((SELECT jsonb_agg(jsonb_build_object(
        'year', y.year, 'tablePresent', EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            WHERE c.relnamespace = p.namespace_id AND c.relname = 'journal_entries_' || y.year
              AND c.relkind IN ('r', 'p')
        )
    ) ORDER BY y.year) FROM years y), '[]'::jsonb),
    'auditMayBeTruncated', EXISTS (SELECT 1 FROM audit_rows GROUP BY year HAVING count(*) = 33),
    'retentionAudit', coalesce((SELECT jsonb_agg(jsonb_build_object(
        'year', year, 'action', action, 'dryRun', dry_run, 'executedAt', executed_at
    ) ORDER BY year, executed_at DESC, id) FROM audit_rows), '[]'::jsonb)
) FROM scope s CROSS JOIN parent p;

COMMIT;
