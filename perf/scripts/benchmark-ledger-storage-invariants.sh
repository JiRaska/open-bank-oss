#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
set -euo pipefail

root="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
migrations="$root/openbank-ledger-service/src/main/resources/db/migration"
container="$(docker run --rm -d --network none -e POSTGRES_HOST_AUTH_METHOD=trust postgres:18.6-alpine)"
trap 'docker stop "$container" >/dev/null' EXIT

for _attempt in {1..30}; do
    if docker exec "$container" pg_isready -U postgres >/dev/null 2>&1; then
        break
    fi
    sleep 1
done
docker exec "$container" pg_isready -U postgres >/dev/null

python3 - "$migrations" <<'PY' | while IFS= read -r migration; do
import pathlib
import sys

paths = pathlib.Path(sys.argv[1]).glob("V*__*.sql")
for path in sorted(paths, key=lambda p: int(p.name.split("__", 1)[0][1:])):
    print(path)
PY
    docker exec -i "$container" psql -U postgres -Xq -v ON_ERROR_STOP=1 -1 < "$migration"
done

docker exec -i "$container" psql -U postgres -Xq -v ON_ERROR_STOP=1 <<'SQL'
INSERT INTO gl_accounts (id, code, name, type, currency_code, is_leaf, is_enabled)
VALUES ('dddd0000-0000-4000-8000-000000000001', 'BENCH73001', 'Synthetic debit', 'ASSET', 'CZK', true, true),
       ('dddd0000-0000-4000-8000-000000000002', 'BENCH73002', 'Synthetic credit', 'LIABILITY', 'CZK', true, true);
CREATE DATABASE guard_on TEMPLATE postgres;
CREATE DATABASE guard_off TEMPLATE postgres;
SQL

docker exec -i "$container" psql -U postgres -d guard_off -Xq -v ON_ERROR_STOP=1 <<'SQL'
CREATE TEMP VIEW storage_guards AS
SELECT tgrelid, tgname
FROM pg_trigger JOIN pg_proc ON pg_proc.oid = tgfoid
WHERE tgparentid = 0 AND proname IN
 ('guard_posted_journal_entry', 'guard_posted_journal_line', 'guard_journal_line_insert',
  'guard_journal_truncate', 'enforce_journal_balance_from_entry', 'enforce_journal_balance_from_line');
DO $$
BEGIN
    IF (SELECT count(*) FROM storage_guards) <> 8 THEN
        RAISE EXCEPTION 'expected all eight ADR-0372 triggers before benchmarking';
    END IF;
END $$;
SELECT format('ALTER TABLE %s DISABLE TRIGGER %I', tgrelid::regclass, tgname)
FROM storage_guards
\gexec
SQL

docker exec -i "$container" sh -c 'cat > /tmp/ledger-bulk.pgbench' <<'SQL'
BEGIN;
CREATE TEMP TABLE sample_journal_ids ON COMMIT DROP AS
SELECT gen_random_uuid() AS id FROM generate_series(1, :journals);
INSERT INTO journal_entries (id, transaction_id, entry_date, value_date, status, created_by)
SELECT id, gen_random_uuid(), DATE '2026-12-13', DATE '2026-12-13', 'POSTED', '00000000-0000-0000-0000-000000000001'
FROM sample_journal_ids;
INSERT INTO journal_lines
    (journal_id, gl_account_id, side, amount, currency_code, base_amount, base_currency, sequence)
SELECT id,
       CASE WHEN n % 2 = 1 THEN 'dddd0000-0000-4000-8000-000000000001'::uuid
            ELSE 'dddd0000-0000-4000-8000-000000000002'::uuid END,
       CASE WHEN n % 2 = 1 THEN 'D' ELSE 'C' END,
       100.00, 'CZK', 100.00, 'CZK', n
FROM sample_journal_ids CROSS JOIN generate_series(1, :lines) AS n;
COMMIT;
SQL

for dimensions in '30 2' '10 20' '1 500'; do
    read -r journals lines <<< "$dimensions"
    for database in guard_on guard_off guard_off guard_on; do
        printf '\n%s journals=%s lines=%s\n' "$database" "$journals" "$lines"
        docker exec "$container" pgbench -n -U postgres -c 1 -t 25 \
            -D "journals=$journals" -D "lines=$lines" -f /tmp/ledger-bulk.pgbench "$database"
    done
done
