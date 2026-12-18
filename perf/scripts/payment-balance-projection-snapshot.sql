-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- Balance DB: provide run_id and both UUID arrays derived from the exact v2 inputs.
\set ON_ERROR_STOP on
\set QUIET on

BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
WITH projection_events AS (
  SELECT journal_entry_id, account_id, currency, delta, transaction_id, entry_date, applied_at
  FROM ledger_projection_event
  -- Either identity keeps mismatches and additional effects visible. Do not select only
  -- expected accounts, amounts or timestamps from this evidence.
  WHERE journal_entry_id = ANY(:'journal_ids'::uuid[])
     OR transaction_id = ANY(:'transaction_ids'::uuid[])
)
SELECT jsonb_build_object(
  'schema_version', 2,
  'source', 'balance-service',
  'run_id', :'run_id',
  'profile_id', 'cz-current-account-5m-v1',
  'profile_version', 1,
  'captured_at', clock_timestamp(),
  'journal_ids', to_jsonb(:'journal_ids'::uuid[]),
  'transaction_ids', to_jsonb(:'transaction_ids'::uuid[]),
  'events', coalesce((
    SELECT jsonb_agg(jsonb_build_object(
      'journal_entry_id', journal_entry_id, 'account_id', account_id,
      'currency', currency, 'delta', delta::text, 'transaction_id', transaction_id,
      'entry_date', entry_date, 'applied_at', applied_at
    ) ORDER BY journal_entry_id, account_id, currency) FROM projection_events
  ), '[]'::jsonb)
);
COMMIT;
