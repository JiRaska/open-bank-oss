#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# A private, disposable PostgreSQL instance; no host ports, connections or mounted data.
set -euo pipefail
cd "$(dirname "$0")"
container=$(docker run --network none --rm -d -e POSTGRES_HOST_AUTH_METHOD=trust \
    -e POSTGRES_DB=ledger_sandbox postgres:18.6-alpine)
trap 'docker rm -f "$container" >/dev/null' EXIT
for _ in {1..60}; do
    if docker exec "$container" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
    sleep 1
done
psql_test() {
    docker exec -i "$container" psql -X -q -U postgres -d "$target" -v ON_ERROR_STOP=1 "$@"
}
shared=false
target=ledger_sandbox
# Apply the full numbered SQL sequence, including the deferred journal guards in V44.
migrations=$(printf '%s\n' ../../src/main/resources/db/migration/V[0-9]*__*.sql | LC_ALL=C sort -V)
while IFS= read -r migration; do
    echo "Applying ${migration##*/}"
    psql_test --single-transaction -f - < "$migration"
done <<< "$migrations"
psql_test <<'SQL'
CREATE ROLE sandbox_close_accounting;
CREATE ROLE sandbox_close_risk;
CREATE ROLE sandbox_close_ledger;
CREATE ROLE sandbox_close_billing;
CREATE ROLE sandbox_close_interest;
CREATE ROLE sandbox_close_lending;
CREATE ROLE interest_owner LOGIN IN ROLE sandbox_close_interest;
CREATE ROLE lending_owner LOGIN IN ROLE sandbox_close_lending;
CREATE ROLE billing_owner LOGIN IN ROLE sandbox_close_billing;
CREATE ROLE reviewer_a LOGIN IN ROLE sandbox_close_accounting;
CREATE ROLE reviewer_b LOGIN IN ROLE sandbox_close_risk;
SQL
psql_test -c "CREATE DATABASE openbank_ledger TEMPLATE ledger_sandbox"
run_fixture() {
    psql_test < install.sql
    for scenario in real_data customer_debit customer_credit customer_both short_correction late_unassigned normal; do
        echo "Fixture $target: $scenario"
        psql_test -v scenario="$scenario" -v shared="$shared" -v start_day="${START_DAY:-2026-02-01}" \
            -v first_amount="${FIRST_RESERVE:-70}" -v later_amount="${LATER_RESERVE:-30}" < test.sql
    done
}
run_fixture
shared=true
target=openbank_ledger
if psql_test < install.sql; then
    echo "Unexpected registration of shared database" >&2
    exit 1
fi
psql_test <<'SQL'
CREATE ROLE sandbox_close_registration NOLOGIN;
SELECT format('COMMENT ON ROLE sandbox_close_registration IS %L',
    format('sandbox-bank:%s:%s:%s',(pg_control_system()).system_identifier,
           (SELECT oid FROM pg_database WHERE datname=current_database()),current_database())) \gexec
SQL
run_fixture
