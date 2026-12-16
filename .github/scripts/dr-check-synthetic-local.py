#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Run a local Ledger logical restore with generated postings and no external network."""

import argparse
from decimal import Decimal
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
LEDGER = ROOT / "openbank-ledger-service"
DR = ROOT / "openbank-infra/gitops/dr-restore-templates"
POSTGRES = "postgres@sha256:9ba53c7d41ea093baf5c1ba635ba5434c4f979880527d49bb7d9237d3193085b"
JAVA = "eclipse-temurin@sha256:435b8f4e4482821627ecde4b9925a38617d9c1d877fabb13cf066501759d08eb"
DB = "synthetic_restore"

FIXTURE = """
BEGIN;
INSERT INTO journal_entries(id,transaction_id,entry_date,value_date,description,status,created_by,synthetic)
SELECT md5('journal-'||i)::uuid, md5('transaction-'||i)::uuid, '2026-07-26','2026-07-26',
       'synthetic restore fixture','POSTED',md5('synthetic actor')::uuid,true
FROM generate_series({first},{last}) i;
INSERT INTO journal_lines(id,journal_id,gl_account_id,side,amount,currency_code,base_amount,base_currency,sequence,sub_account_id)
SELECT md5('line-'||i||side)::uuid,md5('journal-'||i)::uuid,gl.id,side,(100+i)::numeric / 100,
       'CZK',(100+i)::numeric / 100,'CZK',seq,
       CASE WHEN side='C' THEN md5('synthetic pocket')::uuid END
FROM generate_series({first},{last}) i
CROSS JOIN (VALUES ('D',1,'1001'),('C',2,'2001')) v(side,seq,code)
JOIN gl_accounts gl ON gl.code=v.code;
INSERT INTO ledger_idempotency(idempotency_key,journal_id,journal_entry_date)
SELECT 'synthetic-restore-'||i,md5('journal-'||i)::uuid,'2026-07-26' FROM generate_series({first},{last}) i;
COMMIT;
"""

EVIDENCE = """
WITH j AS (SELECT id,transaction_id FROM journal_entries WHERE description='synthetic restore fixture'
           AND synthetic AND status='POSTED'),
l AS (SELECT j.id AS journal_id,side,amount,currency_code,sequence,sub_account_id FROM j JOIN journal_lines jl ON jl.journal_id=j.id),
valid AS (SELECT journal_id,currency_code FROM l GROUP BY 1,2 HAVING count(*)=2
          AND count(*) FILTER (WHERE side='D')=1 AND count(*) FILTER (WHERE side='C')=1
          AND sum(CASE side WHEN 'D' THEN amount ELSE -amount END)=0),
ids AS (SELECT * FROM ledger_idempotency WHERE idempotency_key LIKE 'synthetic-restore-%')
SELECT json_build_object(
 'journal_count',(SELECT count(*) FROM j),'line_count',(SELECT count(*) FROM l),
 'balanced_journals',(SELECT count(*) FROM valid),
 'debit_total',(SELECT sum(amount)::text FROM l WHERE side='D'),
 'credit_total',(SELECT sum(amount)::text FROM l WHERE side='C'),
 'pocket_credit_total',(SELECT sum(amount)::text FROM l WHERE side='C' AND sub_account_id IS NOT NULL),
 'idempotency_count',(SELECT count(*) FROM ids),
 'linked_idempotency_count',(SELECT count(*) FROM ids JOIN j ON ids.journal_id=j.id),
 'posting_hash',(SELECT md5(string_agg(concat_ws('|',journal_id,j.transaction_id,side,amount,currency_code,sequence,sub_account_id),chr(10)
 ORDER BY journal_id,sequence)) FROM l JOIN j ON j.id=l.journal_id)
);
"""


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, **kwargs).stdout


def pinned(value):
    if not re.fullmatch(r"[a-zA-Z0-9._:/-]+@sha256:[0-9a-f]{64}", value):
        raise argparse.ArgumentTypeError("must be a repository reference pinned to a SHA-256 digest")
    return value


def sql(container, statement, capture=False):
    return docker("exec", "-i", container, "psql", "-X", "-U", "postgres", "-d", DB, "-qAt",
                  "-v", "ON_ERROR_STOP=1", input=statement.encode(),
                  stdout=subprocess.PIPE if capture else subprocess.DEVNULL)


def until_ready(command, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        reply = subprocess.run(command, capture_output=True, timeout=5)
        if reply.returncode == 0:
            return reply.stdout
        time.sleep(0.25)
    raise RuntimeError(f"readiness timed out after {timeout} seconds")


def postgres(container, image, owned):
    docker("run", "-d", "--pull=never", "--network", "none", "--name", container,
           "-e", f"POSTGRES_DB={DB}", "-e", "POSTGRES_HOST_AUTH_METHOD=trust", image, stdout=subprocess.DEVNULL)
    owned.append(container)
    until_ready(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres", "-d", DB], 60)


def start_ledger(app, target, image, jar, auth, owned):
    subprocess.run([sys.executable, ROOT / ".github/scripts/dr-check-credentials.py", auth], check=True)
    env = {
        "QUARKUS_CONFIG_LOCATIONS": "file:/dr/application.properties",
        "QUARKUS_DATASOURCE_JDBC_URL": f"jdbc:postgresql://127.0.0.1:5432/{DB}",
        "QUARKUS_DATASOURCE_REACTIVE_URL": f"vertx-reactive:postgresql://127.0.0.1:5432/{DB}",
        "QUARKUS_DATASOURCE_USERNAME": "postgres",
        "QUARKUS_FLYWAY_MIGRATE_AT_START": "false",
        "OPENBANK_OUTBOX_DISPATCH_ENABLED": "false",
        "QUARKUS_SCHEDULER_ENABLED": "false",
        "LEDGER_EVENTS_OUT_ENABLED": "false",
        "QUARKUS_OTEL_SDK_DISABLED": "true",
        "QUARKUS_OIDC_PUBLIC_KEY": (auth / "public-key").read_text(),
        "QUARKUS_OIDC_AUTH_SERVER_URL": "",
        "QUARKUS_OIDC_DISCOVERY_ENABLED": "false",
        "QUARKUS_OIDC_TOKEN_ISSUER": "urn:openbank:dr-check",
        "QUARKUS_OIDC_TOKEN_AUDIENCE": "openbank-dr-check",
        "QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH": "groups",
        "QUARKUS_OIDC_CLIENT_CLIENT_ENABLED": "false",
        "QUARKUS_HTTP_HOST": "127.0.0.1",
        "QUARKUS_MANAGEMENT_HOST": "127.0.0.1",
    }
    opts = [arg for key, value in env.items() for arg in ("-e", f"{key}={value}")]
    docker("run", "-d", "--pull=never", "--network", f"container:{target}", "--name", app,
           "-v", f"{jar}:/app:ro", "-v", f"{DR / 'ledger-dr-check.properties'}:/dr/application.properties:ro",
           *opts, "--entrypoint", "java", image, "-XX:ActiveProcessorCount=2", "-Xmx512m",
           "-jar", "/app/quarkus-run.jar", stdout=subprocess.DEVNULL)
    owned.append(app)
    return (auth / "authorization-header").read_bytes()


def drill(args, work, owned):
    suffix = secrets.token_hex(5)
    source, target, app = (f"openbank-synthetic-dr-{role}-{suffix}" for role in ("src", "dst", "app"))
    jar = LEDGER / "build/quarkus-app"
    if not (jar / "quarkus-run.jar").exists():
        raise RuntimeError("build the Ledger fast-jar with :openbank-ledger-service:quarkusBuild first")
    for image in (args.postgres_image, args.java_image):
        docker("image", "inspect", image, stdout=subprocess.DEVNULL)
    revision = subprocess.check_output(["git", "-C", ROOT, "rev-parse", "HEAD"], text=True).strip()
    migrations = sorted((LEDGER / "src/main/resources/db/migration").glob("V*.sql"),
                        key=lambda path: int(path.name.split("__")[0][1:]))

    postgres(source, args.postgres_image, owned)
    for migration in migrations:
        sql(source, migration.read_text())
    sql(source, FIXTURE.format(first=1, last=120))
    expected = json.loads(sql(source, EVIDENCE, capture=True))
    for key in ("journal_count", "balanced_journals", "idempotency_count", "linked_idempotency_count"):
        require(expected[key] == 120, f"source {key} mismatch")
    require(expected["line_count"] == 240, "source line count mismatch")
    for key in ("debit_total", "credit_total", "pocket_credit_total"):
        require(Decimal(expected[key]) == Decimal("192.60"), f"source {key} mismatch")
    archive = work / "synthetic.backup"
    mark = time.monotonic()
    with archive.open("wb") as file:
        docker("exec", source, "pg_dump", "-U", "postgres", "-d", DB, "--format=custom", "--no-owner", stdout=file)
    backup_time = seconds_since(mark)
    sql(source, FIXTURE.format(first=121, last=121))
    require(json.loads(sql(source, EVIDENCE, capture=True))["journal_count"] == 121, "later marker is missing")
    mark = time.monotonic()
    postgres(target, args.postgres_image, owned)
    db_ready = seconds_since(mark)
    with archive.open("rb") as file:
        docker("exec", "-i", target, "pg_restore", "-U", "postgres", "-d", DB,
               "--exit-on-error", "--single-transaction", "--no-owner", "--no-acl", stdin=file)
    restored = json.loads(sql(target, EVIDENCE, capture=True))
    require(restored == expected, "restored SQL evidence differs from the snapshot")
    restore_verified = seconds_since(mark)

    auth = work / "auth"
    auth.mkdir(mode=0o700)
    header = start_ledger(app, target, args.java_image, jar, auth, owned)
    readiness = until_ready(["docker", "exec", target, "wget", "-qO-", "-T", "2",
                             "http://127.0.0.1:8085/q/health/ready"], 60)
    require(json.loads(readiness).get("status") == "UP", "Ledger did not reach UP")
    app_ready = seconds_since(mark)
    route = "http://127.0.0.1:8101/api/v1/journals/trial-balance?asOf=2026-07-26&scope=SYNTHETIC_ONLY"
    trial = json.loads(docker("exec", "-i", target, "sh", "-c",
                             'IFS= read -r header; exec wget -qO- -T 8 --header "$header" "$1"', "sh", route,
                             input=header, stdout=subprocess.PIPE), parse_float=Decimal)
    require(trial["scope"] == "SYNTHETIC_ONLY" and trial["balanced"] is True, "wrong or unbalanced HTTP scope")
    for field in ("totalDebit", "totalCredit"):
        require(trial[field] == sum((line[field] for line in trial["lines"]), Decimal(0)) == Decimal("192.60"),
                f"HTTP {field} differs from the restored ledger")
    require(len(trial["lines"]) == 2 and all(line["currency"] == "CZK" for line in trial["lines"]),
            "HTTP trial balance included unexpected lines or currencies")
    return {
        "source_tree": revision, "postgres_image": args.postgres_image, "java_image": args.java_image,
        "migration_count": len(migrations), "backup_seconds": backup_time, "target_db_ready_seconds": db_ready,
        "sql_restore_verified_seconds": restore_verified, "ledger_ready_seconds": app_ready,
        "http_reconciliation_verified_seconds": seconds_since(mark), "source_snapshot": expected,
        "restored": restored, "post_snapshot_journals_excluded": 1, "http_scope": trial["scope"],
    }


def seconds_since(mark):
    return round(time.monotonic() - mark, 3)


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postgres-image", default=POSTGRES, type=pinned)
    parser.add_argument("--java-image", default=JAVA, type=pinned)
    args = parser.parse_args()
    owned = []
    with tempfile.TemporaryDirectory(prefix="openbank-synthetic-dr-") as work:
        try:
            evidence = drill(args, Path(work), owned)
        finally:
            cleanup_failed = []
            for container in reversed(owned):
                result = subprocess.run(["docker", "rm", "-f", "-v", container], stdout=subprocess.DEVNULL)
                if result.returncode:
                    cleanup_failed.append(container)
            if cleanup_failed:
                raise RuntimeError(f"could not remove local drill containers: {', '.join(cleanup_failed)}")
    print(json.dumps(evidence, indent=2))


if __name__ == "__main__":
    main()
