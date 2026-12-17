-- Run each page inside the same owner-held repeatable-read, read-only snapshot.
\set ON_ERROR_STOP on
WITH input AS NOT MATERIALIZED (
    SELECT nullif(:'after_account_id', '')::uuid AS after_account_id,
           (current_setting('transaction_isolation') = 'repeatable read'
            AND current_setting('transaction_read_only') = 'on') AS snapshot_mode
),
bounded AS MATERIALIZED (
    SELECT r.account_id
    FROM account_registry r CROSS JOIN input i
    WHERE i.snapshot_mode AND (i.after_account_id IS NULL OR r.account_id > i.after_account_id)
    ORDER BY r.account_id
    LIMIT 1001
),
page AS (
    SELECT count(*) AS found,
           coalesce(jsonb_agg(account_id ORDER BY account_id) FILTER (WHERE position <= 1000),
                    '[]'::jsonb) AS accounts,
           (array_agg(account_id ORDER BY account_id) FILTER (WHERE position <= 1000))[1000] AS cursor
    FROM (SELECT account_id, row_number() OVER (ORDER BY account_id) AS position FROM bounded) ranked
)
SELECT CASE WHEN NOT i.snapshot_mode
    THEN jsonb_build_object('status', 'INCOMPLETE_SESSION')
    ELSE jsonb_build_object(
        'status', CASE WHEN p.found > 1000 THEN 'MORE_PAGES' ELSE 'REGISTRY_SNAPSHOT_END' END,
        'requestedAfterAccountId', i.after_account_id, 'registryAccounts', p.accounts,
        'nextAfterAccountId', CASE WHEN p.found > 1000 THEN p.cursor END,
        'snapshotFingerprint', encode(sha256(convert_to(concat_ws('|',
            pg_backend_pid(), transaction_timestamp(), pg_current_snapshot()), 'UTF8')), 'hex')
    )
END || jsonb_build_object('inventoryComplete', false)
FROM input i CROSS JOIN page p;
