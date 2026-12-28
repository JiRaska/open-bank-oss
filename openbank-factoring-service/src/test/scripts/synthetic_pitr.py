#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Local-only physical backup and WAL replay of generated factoring accounting state."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time
import uuid

POSTGRES = "postgres@sha256:9ba53c7d41ea093baf5c1ba635ba5434c4f979880527d49bb7d9237d3193085b"
MIGRATIONS = Path(__file__).resolve().parents[2] / "main/resources/db/migration"
DB = "synthetic_factoring_restore"
RESTORE_POINT = "synthetic_factoring_cut"
AFTER_LATE_COMMIT = "synthetic_factoring_after_late_commit"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, **kwargs).stdout


def sql(container, statement):
    return docker("exec", "-i", container, "psql", "-X", "-U", "postgres", "-d", DB, "-qAt",
                  "-v", "ON_ERROR_STOP=1", input=statement.encode(), stdout=subprocess.PIPE).decode().strip()


def wait_for(command, description, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = subprocess.run(command, capture_output=True, timeout=5)
        if result.returncode == 0:
            return
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {description}")


def start_postgres(name, run, image, owned, options, command):
    # No ports, network, cloud credentials, shared named volumes or image downloads.
    container = docker("run", "-d", "--pull=never", "--network", "none", "--name", name,
                       "--label", f"openbank.synthetic-factoring-pitr={run}",
                       "-e", f"POSTGRES_DB={DB}", "-e", "POSTGRES_HOST_AUTH_METHOD=trust",
                       *options, image, *command, stdout=subprocess.PIPE).decode().strip()
    owned.append(container)
    wait_for(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres", "-d", DB],
             "local PostgreSQL")
    return container


# The generated state at the target contains all recovery states. The FAILED collection preserves
# journal proof and reserved cash, the POSTED funding preserves journal proof without projection,
# and each command reservation retains the original result across a restore.
FIXTURE = """
BEGIN;
INSERT INTO factoring_facilities VALUES ('facility', 'synthetic-seller', 200000, .8, .01, '2026-01-01T00:00:00Z');
INSERT INTO factoring_debtor_limits (debtor_ico, credit_limit, updated_at)
 VALUES ('00000000', 200000, '2026-01-01T00:00:00Z');
INSERT INTO factoring_party_links (party_id, facility_id, debtor_ico, evidence_id, evidence_version, verified_at, valid_until)
 VALUES ('00000000-0000-4000-8000-000000000011', 'facility', '00000000',
 '00000000-0000-4000-8000-000000000012', 1, '2026-01-01T00:00:00Z', '2030-01-01T00:00:00Z');
INSERT INTO factoring_debtor_limit_reviews (id, debtor_ico, proposed_limit, baseline_limit, baseline_version,
 proposed_by, proposer_person_id, proposed_at, expires_at, status)
 VALUES ('synthetic-review', '00000000', 250000, 200000, 1, 'synthetic-maker', 'staff-1',
 '2026-01-01T00:00:00Z', '2026-01-02T00:00:00Z', 'PENDING');
INSERT INTO factoring_receivables (id, facility_id, seller_id, debtor_ico, invoice_number, invoice_key,
 original_value, outstanding_value, funded_amount, collected_amount, credited_amount, recourse_amount,
 due_date, status, verified_by, approved_by, created_at, funding_journal_id, funding_record_only_id)
VALUES
 ('invoice-a', 'facility', 'synthetic-seller', '00000000', 'SYNTHETIC-1', 'SYNTHETIC-1',
  100000, 100000, 80000, 0, 0, 0, '2026-02-01', 'FUNDED', 'synthetic-maker', 'synthetic-checker',
  '2026-01-01T00:00:00Z', 'journal-a', 'tx-a'),
 ('invoice-b', 'facility', 'synthetic-seller', '00000000', 'SYNTHETIC-2', 'SYNTHETIC-2',
  50000, 50000, 40000, 0, 0, 0, '2026-02-01', 'FUNDING_PENDING', 'synthetic-maker', 'synthetic-checker',
  '2026-01-01T00:00:00Z', NULL, NULL),
 ('invoice-c', 'facility', 'synthetic-seller', '00000000', 'SYNTHETIC-3', 'SYNTHETIC-3',
  50000, 50000, 40000, 0, 0, 0, '2026-02-01', 'FUNDING_PENDING', 'synthetic-maker', 'synthetic-checker',
  '2026-01-01T00:00:00Z', NULL, NULL);
INSERT INTO factoring_receipts VALUES ('receipt-a', 'synthetic-receipt', 30000, 0, '2026-01-01T00:00:00Z', 0);
INSERT INTO factoring_allocations (id, receipt_id, receivable_id, amount, created_at)
 VALUES ('allocation-a', 'receipt-a', 'invoice-a', 30000, '2026-01-01T00:00:00Z');
INSERT INTO factoring_accounting_operations
 (id, kind, aggregate_id, receivable_id, amount, actor, entry_date, transaction_id,
  idempotency_key, status, journal_id, record_only_id, failure, created_at, updated_at)
VALUES
 ('invoice-a', 'FUNDING', 'invoice-a', 'invoice-a', 80000, 'synthetic-maker', '2026-01-01', 'tx-a',
  'factoring:funding:invoice-a', 'RECORDED', 'journal-a', 'tx-a', NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
 ('allocation-a', 'COLLECTION', 'allocation-a', 'invoice-a', 30000, 'synthetic-maker', '2026-01-01', 'tx-collection',
  'factoring:collection:allocation-a', 'FAILED', 'journal-collection', NULL, 'synthetic refusal', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
 ('invoice-b', 'FUNDING', 'invoice-b', 'invoice-b', 40000, 'synthetic-maker', '2026-01-01', 'tx-b',
  'factoring:funding:invoice-b', 'POSTED', 'journal-b', NULL, NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'),
 ('invoice-c', 'FUNDING', 'invoice-c', 'invoice-c', 40000, 'synthetic-maker', '2026-01-01', 'tx-c',
  'factoring:funding:invoice-c', 'PENDING', NULL, NULL, NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');
INSERT INTO factoring_events VALUES ('event-a', 'invoice-a', 'ACCOUNTING_FAILED', 'synthetic-worker',
 'synthetic fixture', '2026-01-01T00:00:00Z');
INSERT INTO factoring_idempotency_commands
 SELECT 'command-' || id, repeat('a',64),
  CASE WHEN kind = 'FUNDING' THEN 'RECEIVABLE:' ELSE 'ALLOCATION:' END || id, '2026-01-01T00:00:00Z'
 FROM factoring_accounting_operations;
INSERT INTO factoring_idempotency_commands VALUES
 ('synthetic-retry',repeat('c',64),'ACCOUNTING:allocation-a','2026-01-01T00:00:00Z');
COMMIT;
"""

# Snapshot includes every table, stable ordering and all stored operation/command references.
TABLES = {
    "factoring_facilities": "id", "factoring_debtor_limits": "debtor_ico", "factoring_receivables": "id",
    "factoring_receipts": "id", "factoring_allocations": "id", "factoring_accounting_operations": "id",
    "factoring_events": "id", "factoring_idempotency_commands": "command_key",
    "factoring_debtor_limit_reviews": "id",
    "factoring_party_links": "party_id",
}


def fixture_ids(statement):
    identifiers = {name: str(uuid.UUID(int=index)) for index, name in enumerate(
        ("invoice-a", "invoice-b", "invoice-c", "allocation-a", "receipt-a", "event-a", "journal-a",
         "journal-b", "journal-collection"), 1)}
    identifiers["'facility'"] = f"'{uuid.UUID(int=10)}'"
    for placeholder, kind, aggregate in (("tx-a", "funding", "invoice-a"), ("tx-b", "funding", "invoice-b"),
                                         ("tx-c", "funding", "invoice-c"), ("tx-collection", "collection", "allocation-a")):
        key = f"factoring:{kind}:{identifiers[aggregate]}"
        identifiers[placeholder] = str(uuid.UUID(bytes=hashlib.md5(key.encode()).digest(), version=3))
    for placeholder, value in sorted(identifiers.items(), key=lambda item: -len(item[0])):
        statement = statement.replace(placeholder, value)
    return statement


def snapshot(container):
    fields = [f"'{table}', (SELECT jsonb_agg(to_jsonb(t) ORDER BY {key}) FROM {table} t)"
              for table, key in TABLES.items()]
    return sql(container, f"SELECT jsonb_build_object({', '.join(fields)});")


def verify_constraints(container):
    sql(container, fixture_ids("""
DO $$ BEGIN
    BEGIN
        UPDATE factoring_debtor_limit_reviews SET status = 'APPROVED', decided_by = 'other-account',
            decider_person_id = proposer_person_id, decided_at = proposed_at, reason = 'synthetic'
            WHERE id = 'synthetic-review';
        RAISE EXCEPTION 'same-person decision accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_debtor_limit_reviews SET status = 'REJECTED', decided_by = proposed_by,
            decider_person_id = 'staff-2', decided_at = proposed_at, reason = 'synthetic'
            WHERE id = 'synthetic-review';
        RAISE EXCEPTION 'same-account rejection accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_debtor_limit_reviews SET status = 'APPROVED', decided_by = 'checker',
            decider_person_id = 'staff-2', decided_at = expires_at, reason = 'synthetic'
            WHERE id = 'synthetic-review';
        RAISE EXCEPTION 'expired decision accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_party_links SET valid_until = verified_at;
        RAISE EXCEPTION 'empty evidence window accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_party_links SET evidence_version = -1;
        RAISE EXCEPTION 'negative attestation revision accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO factoring_idempotency_commands SELECT * FROM factoring_idempotency_commands LIMIT 1;
        RAISE EXCEPTION 'duplicate command accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_accounting_operations SET idempotency_key = 'factoring:funding:invoice-a'
         WHERE id = 'invoice-c';
        RAISE EXCEPTION 'duplicate accounting identity accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_receivables SET invoice_key = 'SYNTHETIC-1' WHERE id = 'invoice-c';
        RAISE EXCEPTION 'duplicate normalized invoice accepted';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    BEGIN
        UPDATE factoring_events SET details = 'unexpected rewrite' WHERE id = 'event-a';
        RAISE EXCEPTION 'append-only event rewrite accepted';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM <> 'factoring_events is append-only' THEN RAISE; END IF;
    END;
END $$;
"""))


def drill(image, work, run, owned):
    for child in ("base", "wal"):
        path = work / child
        path.mkdir()
        path.chmod(0o777)  # Only the owner can access the parent temporary directory on the host.
    source = start_postgres(f"ob-factoring-pitr-source-{run}", run, image, owned,
                            ("-v", f"{work}:/dr-data"), ("postgres", "-c", "archive_mode=on", "-c",
                             "archive_command=cp %p /dr-data/wal/%f"))
    migrations = sorted(MIGRATIONS.glob("V*.sql"), key=lambda path: int(path.name.split("__")[0][1:]))
    require(bool(migrations), "No factoring migrations found")
    for migration in migrations:
        sql(source, migration.read_text())
    mark = time.monotonic()
    docker("exec", "--user", "postgres", source, "pg_basebackup", "-U", "postgres", "-D", "/dr-data/base",
           "--wal-method=stream", "--checkpoint=fast", stdout=subprocess.DEVNULL)
    backup_seconds = round(time.monotonic() - mark, 3)
    sql(source, fixture_ids(FIXTURE))
    expected_raw = snapshot(source)
    expected = json.loads(expected_raw)
    expected_states = {row["status"] for row in expected["factoring_accounting_operations"]}
    require(expected_states == {"PENDING", "POSTED", "RECORDED", "FAILED"}, "Missing source recovery state")
    require(len(expected["factoring_idempotency_commands"]) == 5, "Missing source command reservations")
    segment = sql(source, f"SELECT pg_walfile_name(pg_create_restore_point('{RESTORE_POINT}'));")
    # A committed later command is archived too. Its absence on the restored target proves replay
    # stopped at the named recovery point, rather than running out of WAL prematurely.
    sql(source, fixture_ids("INSERT INTO factoring_idempotency_commands VALUES ('later-marker',repeat('b',64),'ACCOUNTING:allocation-a',now());"))
    require(len(json.loads(snapshot(source))["factoring_idempotency_commands"]) == 6, "Missing later commit")
    require(sql(source, "SELECT count(*) FROM factoring_idempotency_commands WHERE command_key='later-marker';") == "1",
            "Later marker was not committed")
    # Record another named WAL marker causally after the late transaction commit. The segment
    # containing that record must reach the archive, including preceding segments on rotation.
    late_segment = sql(source, f"SELECT pg_walfile_name(pg_create_restore_point('{AFTER_LATE_COMMIT}'));")
    sql(source, "SELECT pg_switch_wal();")
    for wal_segment in {segment, late_segment}:
        require(bool(re.fullmatch(r"[0-9A-F]{24}", wal_segment)), "Invalid WAL segment name")
        wait_for(["docker", "exec", source, "sh", "-c",
                  'test -s "/dr-data/wal/$1" && test -f "$PGDATA/pg_wal/archive_status/$1.done"', "sh", wal_segment],
                 "local archived WAL")
    bootstrap = f'''set -eu
mkdir -p "$PGDATA"
cp -a /dr-data/base/. "$PGDATA/"
touch "$PGDATA/recovery.signal"
exec docker-entrypoint.sh postgres -c archive_mode=off \\
  -c "restore_command=cp /dr-data/wal/%f %p" -c recovery_target_name={RESTORE_POINT} -c recovery_target_action=promote
'''
    mark = time.monotonic()
    target = start_postgres(f"ob-factoring-pitr-target-{run}", run, image, owned,
                            ("-v", f"{work}:/dr-data:ro", "--entrypoint", "sh"), ("-c", bootstrap))
    wait_for(["docker", "exec", target, "sh", "-c",
              'psql -X -U postgres -d "$1" -qAt -c "$2" | grep -qx t', "sh", DB,
              "SELECT NOT pg_is_in_recovery() AND pg_last_wal_replay_lsn() IS NOT NULL;"], "PITR promotion")
    restored_raw = snapshot(target)
    require(sql(target, "SELECT count(*) FROM factoring_idempotency_commands WHERE command_key='later-marker';") == "0",
            "Recovery replayed the deliberately later commit")
    require(restored_raw == expected_raw, "Restored factoring data differs from the exact source cut")
    restored = json.loads(restored_raw)
    verify_constraints(target)
    require(snapshot(target) == expected_raw, "Constraint checks changed the restored fixture")
    return {"result": "PASS", "coverage": "local-postgresql-filesystem-pitr-only", "image": image,
            "migration_count": len(migrations), "migration_sha256": hashlib.sha256(
                b"".join(migration.name.encode() + b"\0" + migration.read_bytes() + b"\0" for migration in migrations)).hexdigest(),
            "rows": {key: len(rows) for key, rows in restored.items()},
            "accounting_states": sorted(expected_states), "snapshot_sha256": hashlib.sha256(
                restored_raw.encode()).hexdigest(),
            "recovery_target_name": RESTORE_POINT, "later_commit_excluded": True,
            "duplicate_constraints_and_event_append_only": "verified",
            "base_backup_seconds": backup_seconds, "restore_and_sql_check_seconds": round(time.monotonic() - mark, 3)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postgres-image", default=POSTGRES)
    args = parser.parse_args()
    require(bool(re.fullmatch(r"[a-zA-Z0-9._:/-]+@sha256:[0-9a-f]{64}", args.postgres_image)), "Use a pinned local image")
    docker("image", "inspect", args.postgres_image, stdout=subprocess.DEVNULL)
    run = uuid.uuid4().hex[:12]
    owned = []
    with tempfile.TemporaryDirectory(prefix="ob-factoring-pitr-") as temp:
        try:
            evidence = drill(args.postgres_image, Path(temp), run, owned)
        finally:
            failures = []
            for container in reversed(owned):
                # IDs are allocated by the current run. Check its unique label before cleanup.
                inspection = subprocess.run(["docker", "inspect", "--format",
                    '{{index .Config.Labels "openbank.synthetic-factoring-pitr"}}', container], capture_output=True, text=True)
                if inspection.returncode or inspection.stdout.strip() != run or subprocess.run(["docker", "rm", "-f", "-v", container], stdout=subprocess.DEVNULL).returncode:
                    failures.append(container)
            require(not failures, "Failed to clean up owned synthetic PITR containers")
    print(json.dumps(evidence, indent=2))


if __name__ == "__main__":
    main()
