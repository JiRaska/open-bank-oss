#!/usr/bin/env python3
"""Run the V22 cross-date contender probe in an isolated sandbox schema.

The probe never inserts into public.transactions. It applies the reviewed V22 SQL only to
three synthetic tables in a unique temporary schema, then removes that schema. It is not a
Flyway migration, repair, rerun, application deployment, or financial transaction.
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import pathlib
import re
import select
import subprocess
import time
import uuid
from dataclasses import dataclass

ROOT = pathlib.Path(__file__).resolve().parents[2]
MIGRATION = (
    ROOT
    / "openbank-transaction-service/src/main/resources/db/migration/V22__global_transaction_idempotency.sql"
)
IDENTIFIER = re.compile(r"v22_acceptance_[0-9a-f]{32}")


def utc_now() -> str:
    return dt.datetime.now(dt.UTC).isoformat().replace("+00:00", "Z")


def migration_bytes() -> bytes:
    data = MIGRATION.read_bytes()
    if b"\x00" in data:
        raise ValueError("V22 contains a NUL byte")
    return data


def build_setup_sql(schema: str, migration: str) -> str:
    if not IDENTIFIER.fullmatch(schema):
        raise ValueError("unsafe generated schema")
    return f"""
CREATE SCHEMA {schema};
SET search_path TO {schema};
CREATE TABLE transactions (
    idempotency_key varchar(100), id uuid, booking_date date
) PARTITION BY RANGE (booking_date);
CREATE TABLE transactions_2025 PARTITION OF transactions
    FOR VALUES FROM ('2025-01-01') TO ('2026-01-01');
CREATE TABLE transactions_2026 PARTITION OF transactions
    FOR VALUES FROM ('2026-01-01') TO ('2027-01-01');
BEGIN;
{migration}
COMMIT;
SELECT 'V22_SETUP_DONE';
"""


def build_first_sql(schema: str, key: str, winner: str) -> str:
    return f"""
SET search_path TO {schema};
BEGIN;
INSERT INTO transactions_2025 VALUES ('{key}', '{winner}', '2025-01-02');
SELECT 'FIRST_PID=' || pg_backend_pid();
"""


def build_contender_sql(schema: str, key: str, loser: str) -> str:
    return f"""
\\set VERBOSITY verbose
SET search_path TO {schema};
BEGIN;
INSERT INTO transactions_2026 VALUES ('{key}', '{loser}', '2026-01-02');
COMMIT;
SELECT 'UNEXPECTED_SECOND_COMMIT';
"""


@dataclass
class PsqlSession:
    process: subprocess.Popen[str]
    output: list[str]


def psql_command(args: argparse.Namespace) -> list[str]:
    return [
        "kubectl",
        "-n",
        args.namespace,
        "exec",
        "-i",
        args.pod,
        "-c",
        "postgres",
        "--",
        "psql",
        "-X",
        "-q",
        "-v",
        "ON_ERROR_STOP=1",
        "-t",
        "-A",
        "-U",
        "postgres",
        "-d",
        args.database,
    ]


def start_session(args: argparse.Namespace) -> PsqlSession:
    process = subprocess.Popen(
        psql_command(args),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    return PsqlSession(process=process, output=[])


def send(session: PsqlSession, sql: str) -> None:
    if session.process.stdin is None:
        raise RuntimeError("psql stdin is closed")
    session.process.stdin.write(sql + "\n")
    session.process.stdin.flush()


def read_until(session: PsqlSession, marker: str, timeout: float) -> str:
    if session.process.stdout is None:
        raise RuntimeError("psql stdout is closed")
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        ready, _, _ = select.select(
            [session.process.stdout], [], [], min(1.0, deadline - time.monotonic())
        )
        if not ready:
            continue
        line = session.process.stdout.readline()
        if not line:
            break
        session.output.append(line)
        if marker in line:
            return "".join(session.output)
    raise TimeoutError(
        f"marker {marker!r} not observed; output={''.join(session.output)[-2000:]}"
    )


def scalar(args: argparse.Namespace, sql: str) -> str:
    command = psql_command(args) + ["-c", sql]
    result = subprocess.run(
        command, check=True, capture_output=True, text=True, timeout=args.timeout
    )
    return result.stdout.strip()


def wait_until_blocked(
    args: argparse.Namespace, winner_pid: str, contender: PsqlSession
) -> None:
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline:
        if contender.process.poll() is not None:
            raise RuntimeError("contender exited before the required lock wait")
        blocked = scalar(
            args,
            f"SELECT count(*) FROM pg_stat_activity "
            f"WHERE {int(winner_pid)} = ANY(pg_blocking_pids(pid));",
        )
        if blocked == "1":
            return
        time.sleep(0.1)
    raise TimeoutError(
        "cross-date contender did not wait on the uncommitted global claim"
    )


def cleanup(args: argparse.Namespace, schema: str) -> None:
    if IDENTIFIER.fullmatch(schema):
        scalar(args, f"DROP SCHEMA IF EXISTS {schema} CASCADE;")


def run(args: argparse.Namespace) -> dict[str, object]:
    schema = f"v22_acceptance_{uuid.uuid4().hex}"
    key = f"v22-acceptance-{uuid.uuid4()}"
    winner = str(uuid.uuid4())
    loser = str(uuid.uuid4())
    raw_migration = migration_bytes()
    public_before = scalar(args, "SELECT count(*) FROM public.transactions;")
    first = start_session(args)
    second: PsqlSession | None = None
    evidence: dict[str, object] = {
        "status": "FAIL",
        "observed_at": utc_now(),
        "environment": args.environment,
        "database": args.database,
        "schema": schema,
        "migration_sha256": hashlib.sha256(raw_migration).hexdigest(),
        "subject_digest": args.subject_digest,
        "source_commit": args.source_commit,
        "public_transaction_count_before": int(public_before),
    }
    try:
        send(first, build_setup_sql(schema, raw_migration.decode()))
        read_until(first, "V22_SETUP_DONE", args.timeout)
        send(first, build_first_sql(schema, key, winner))
        output = read_until(first, "FIRST_PID=", args.timeout)
        winner_pid = next(
            line.strip().split("=")[1]
            for line in output.splitlines()
            if line.startswith("FIRST_PID=")
        )
        second = start_session(args)
        send(second, build_contender_sql(schema, key, loser))
        wait_until_blocked(args, winner_pid, second)
        send(first, "COMMIT;\n")
        assert second.process.stdin is not None
        second.process.stdin.close()
        contender_output = "".join(second.output) + second.process.stdout.read()  # type: ignore[union-attr]
        contender_rc = second.process.wait(timeout=args.timeout)
        if (
            contender_rc == 0
            or "23505" not in contender_output
            or "UNEXPECTED_SECOND_COMMIT" in contender_output
        ):
            raise RuntimeError(
                f"contender did not fail with SQLSTATE 23505: {contender_output[-2000:]}"
            )
        send(
            first,
            f"""
SELECT 'COUNTS=' || (SELECT count(*) FROM transactions WHERE idempotency_key = '{key}')
    || '|' || (SELECT count(*) FROM transaction_idempotency_keys WHERE idempotency_key = '{key}');
""",
        )
        counts_output = read_until(first, "COUNTS=", args.timeout)
        counts = next(
            line.strip().split("=")[1]
            for line in counts_output.splitlines()
            if line.startswith("COUNTS=")
        )
        if counts != "1|1":
            raise RuntimeError(f"unexpected synthetic row/claim counts: {counts}")
        send(first, f"DROP SCHEMA {schema} CASCADE;\nSELECT 'CLEANUP_DONE';\n")
        read_until(first, "CLEANUP_DONE", args.timeout)
        public_after = scalar(args, "SELECT count(*) FROM public.transactions;")
        if public_after != public_before:
            raise RuntimeError(
                "public transaction count changed during the isolated probe"
            )
        evidence.update(
            {
                "status": "PASS",
                "winner_pid": int(winner_pid),
                "contender_sqlstate": "23505",
                "synthetic_transaction_count": 1,
                "synthetic_claim_count": 1,
                "public_transaction_count_after": int(public_after),
                "schema_removed": True,
                "completed_at": utc_now(),
            }
        )
        return evidence
    finally:
        for session in (first, second):
            if session is not None and session.process.poll() is None:
                session.process.terminate()
                try:
                    session.process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    session.process.kill()
        if evidence["status"] != "PASS":
            cleanup(args, schema)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--environment", default="openbank-sandbox")
    parser.add_argument("--namespace", default="payments")
    parser.add_argument("--pod", default="transaction-db-1")
    parser.add_argument("--database", default="openbank_transactions")
    parser.add_argument("--subject-digest", required=True)
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--timeout", type=float, default=30.0)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    evidence = run(args)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(evidence, indent=2) + "\n")
    print(json.dumps(evidence, indent=2))


if __name__ == "__main__":
    main()
