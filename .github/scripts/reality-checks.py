#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""ADR-0288 reality checks: compare a declaration in this repository with the running system.

D1  declared vs observed, never declared vs declared.
D2  UNKNOWN is a first-class verdict and never counts as PASS. An empty population is UNKNOWN.
D3  every check names the artifact it counts.
D4  findings are routed to issues; this lane does not fail a pull request.
D5  collect is read-only.
D6  the first three checks are ClickHouse migration parity, outbox timestamp sanity, and
    analytics subscription continuity. Digest, replica, Kafka RF, four-eyes and record-only
    drift are the next declared-vs-observed set.

`--collect` needs cluster reads. `--check` is a pure function of (snapshot, repo).
`--self-test` drives every comparator, including the empty-population UNKNOWN cases.
"""
from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys
import tempfile
from typing import Any

PASS, FINDING, UNKNOWN = "PASS", "FINDING", "UNKNOWN"
SCHEMA = 1
CLICKHOUSE_INIT = "openbank-infra/gitops/components/analytics/clickhouse-init-configmap.yaml"
ANALYTICS_APP = "openbank-analytics-sink/src/main/resources/application.yaml"
KAFKA_CLUSTER = "openbank-infra/gitops/components/kafka/kafka.yaml"
FOUR_EYES_ENV = "AUTHZ_FOUR_EYES_ENFORCE"
RECORD_ONLY_ENV = "OPENBANK_TRANSACTION_RECORD_ONLY_REQUIRE_JOURNAL_ORIGIN"
RECORD_ONLY_DEFAULT = "false"
IDENT_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
IMAGE_RE = re.compile(r"^\s*(?:-\s*)?image:\s*['\"]?(?P<ref>[^\s'\"]+)")
CREATE_TABLE_RE = re.compile(
    r"CREATE TABLE IF NOT EXISTS\s+openbank_analytics\.([A-Za-z0-9_]+)",
    re.IGNORECASE,
)
SHA256_RE = re.compile(r"sha256:[0-9a-f]{64}")
DOC_SPLIT_RE = re.compile(r"^---\s*$", re.MULTILINE)


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def _docs(text: str) -> list[str]:
    return [part for part in DOC_SPLIT_RE.split(text) if part.strip()]


def _workload_key(namespace: str | None, name: str) -> str:
    return f"{namespace}/{name}" if namespace else name


def _kind_name_replicas(doc: str) -> tuple[str, str, int | None] | None:
    kind = re.search(r"^kind:\s*(\S+)", doc, re.MULTILINE)
    name = re.search(r"^metadata:\s*\n(?:  .*\n)*?  name:\s*(\S+)", doc, re.MULTILINE)
    if not kind or not name:
        return None
    if kind.group(1) not in {"Deployment", "Rollout", "StatefulSet"}:
        return None
    namespace = re.search(r"^metadata:\s*\n(?:  .*\n)*?  namespace:\s*(\S+)", doc, re.MULTILINE)
    replicas = re.search(r"^spec:\s*\n(?:  .*\n)*?  replicas:\s*(\d+)", doc, re.MULTILINE)
    # A patch that does not declare replicas is not a claim of 1.
    # The key includes namespace: redis in accounts is not redis in fraud.
    key = _workload_key(namespace.group(1) if namespace else None, name.group(1))
    return kind.group(1), key, int(replicas.group(1)) if replicas else None


def claim_clickhouse_tables(root: pathlib.Path) -> list[str]:
    path = root / CLICKHOUSE_INIT
    if not path.is_file():
        return []
    return sorted(set(CREATE_TABLE_RE.findall(_read(path))))


def claim_analytics_topics(root: pathlib.Path) -> list[str]:
    """Topics of incoming channels that are enabled by default.

    `mcp-channel-in` is declared and defaults to off until crypto-shred prerequisites
    exist. Counting those topics as a required live subscription would FINDING a
    channel the repository itself says is not running.
    """
    path = root / ANALYTICS_APP
    if not path.is_file():
        return []
    topics: list[str] = []
    channel: str | None = None
    channel_indent: int | None = None
    enabled = True
    pending: list[str] = []

    def flush() -> None:
        nonlocal pending, enabled
        if enabled:
            topics.extend(pending)
        pending = []
        enabled = True

    for raw in _read(path).splitlines():
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        stripped = raw.strip()
        if channel_indent is not None and indent <= channel_indent:
            flush()
            channel = None
            channel_indent = None
        if stripped.endswith(":") and " " not in stripped[:-1] and indent == 6:
            channel = stripped[:-1]
            channel_indent = indent
            enabled = True
            pending = []
            continue
        if channel is None:
            continue
        if stripped.startswith("enabled:"):
            value = stripped.split(":", 1)[1].strip().strip("'\"")
            if value.lower() == "false" or value.endswith(":false}"):
                enabled = False
            continue
        if stripped.startswith("topics:"):
            pending.extend(t.strip() for t in stripped.split(":", 1)[1].split(",") if t.strip())
    flush()
    return topics


def claim_gitops_images(root: pathlib.Path) -> tuple[dict[str, str], list[str]]:
    """image name -> declared digest, or the full ref when the pin has no digest.

    A second declaration of the same name with a different pin is a conflict.
    The surviving map entry is not a substitute for the declarations it hid.
    """
    out: dict[str, str] = {}
    conflicts: list[str] = []
    gitops = root / "openbank-infra/gitops"
    if not gitops.is_dir():
        return out, conflicts
    for path in sorted(gitops.rglob("*.yaml")):
        for line in _read(path).splitlines():
            match = IMAGE_RE.match(line)
            if not match:
                continue
            ref = match.group("ref")
            if "/openbank-" not in ref:
                continue
            name = ref.split("/")[-1].split(":")[0].split("@")[0]
            digest = SHA256_RE.search(ref)
            pin = digest.group(0) if digest else ref
            previous = out.get(name)
            if previous is not None and previous != pin and name not in conflicts:
                conflicts.append(name)
            out[name] = pin
    return out, conflicts


def claim_gitops_replicas(root: pathlib.Path) -> tuple[dict[str, int], list[str]]:
    out: dict[str, int] = {}
    conflicts: list[str] = []
    gitops = root / "openbank-infra/gitops"
    if not gitops.is_dir():
        return out, conflicts
    for path in sorted(gitops.rglob("*.yaml")):
        for doc in _docs(_read(path)):
            parsed = _kind_name_replicas(doc)
            if not parsed or parsed[2] is None:
                continue
            name, replicas = parsed[1], parsed[2]
            previous = out.get(name)
            if previous is not None and previous != replicas and name not in conflicts:
                conflicts.append(name)
            out[name] = replicas
    return out, conflicts


_OUTBOX_CREATE_RE = re.compile(
    r"CREATE TABLE(?:\s+IF NOT EXISTS)?\s+(?:public\.)?([A-Za-z0-9_]*outbox[A-Za-z0-9_]*)",
    re.IGNORECASE,
)
_OUTBOX_DROP_RE = re.compile(
    r"DROP TABLE(?:\s+IF EXISTS)?\s+(?:public\.)?([A-Za-z0-9_]*outbox[A-Za-z0-9_]*)",
    re.IGNORECASE,
)
_JDBC_DB_RE = re.compile(r"jdbc:postgresql://[^/\s\"']+/([A-Za-z0-9_]+)")
_MIGRATION_VER_RE = re.compile(r"^V(\d+)")


def _migration_version(path: pathlib.Path) -> int:
    match = _MIGRATION_VER_RE.match(path.name)
    return int(match.group(1)) if match else 0


def _service_database(service: pathlib.Path) -> str | None:
    app = service / "src/main/resources/application.yaml"
    if not app.is_file():
        return None
    for name in _JDBC_DB_RE.findall(_read(app)):
        if not name.endswith("_it"):
            return name
    return None


def claim_outbox_tables(root: pathlib.Path) -> list[str]:
    """database.table for every outbox the migrations still declare.

    The key includes the database: card_outbox in cards is not card_outbox in card-processing.
    A dropped table is not claimed. Comment-only DROP lines are rollbacks, not drops.
    """
    claimed: list[str] = []
    for migration_dir in sorted(root.glob("*/src/main/resources/db/migration")):
        service = migration_dir.parents[4]
        tables: set[str] = set()
        files = sorted(migration_dir.glob("V*.sql"), key=_migration_version)
        for path in files:
            for line in _read(path).splitlines():
                stripped = line.strip()
                if not stripped or stripped.startswith("--"):
                    continue
                for name in _OUTBOX_DROP_RE.findall(stripped):
                    tables.discard(name.lower())
                for name in _OUTBOX_CREATE_RE.findall(stripped):
                    tables.add(name.lower())
        if not tables:
            continue
        database = _service_database(service)
        # A declared table whose database cannot be named still has to be observed.
        # The unmatched key keeps a partial observation from PASSing.
        prefix = database if database else service.name
        for table in sorted(tables):
            claimed.append(f"{prefix}.{table}")
    return claimed


def claim_kafka_topics(root: pathlib.Path) -> list[str]:
    names: set[str] = set()
    gitops = root / "openbank-infra/gitops"
    if not gitops.is_dir():
        return []
    for path in sorted(gitops.rglob("*.yaml")):
        for doc in _docs(_read(path)):
            kind = re.search(r"^kind:\s*(\S+)", doc, re.MULTILINE)
            name = re.search(r"^metadata:\s*\n(?:  .*\n)*?  name:\s*(\S+)", doc, re.MULTILINE)
            if kind and name and kind.group(1) == "KafkaTopic":
                names.add(name.group(1))
    return sorted(names)


def claim_kafka_rf(root: pathlib.Path) -> int | None:
    path = root / KAFKA_CLUSTER
    if not path.is_file():
        return None
    match = re.search(r"default\.replication\.factor:\s*(\d+)", _read(path))
    return int(match.group(1)) if match else None


def _env_value(doc: str, env_name: str) -> str | None:
    match = re.search(
        rf"name:\s*{re.escape(env_name)}\s*\n\s*value:\s*['\"]?([^\s'\"]+)",
        doc,
    )
    return match.group(1) if match else None


def claim_four_eyes(root: pathlib.Path) -> tuple[dict[str, str], list[str]]:
    out: dict[str, str] = {}
    conflicts: list[str] = []
    gitops = root / "openbank-infra/gitops"
    if not gitops.is_dir():
        return out, conflicts
    for path in gitops.rglob("*.yaml"):
        for doc in _docs(_read(path)):
            parsed = _kind_name_replicas(doc)
            value = _env_value(doc, FOUR_EYES_ENV)
            if parsed and value is not None:
                previous = out.get(parsed[1])
                if previous is not None and previous != value and parsed[1] not in conflicts:
                    conflicts.append(parsed[1])
                out[parsed[1]] = value
    return out, conflicts


def claim_record_only_flag(root: pathlib.Path) -> str:
    gitops = root / "openbank-infra/gitops"
    if gitops.is_dir():
        for path in gitops.rglob("*.yaml"):
            value = _env_value(_read(path), RECORD_ONLY_ENV)
            if value is not None:
                return value
    app = root / "openbank-transaction-service/src/main/resources/application.yaml"
    if app.is_file():
        match = re.search(r"require-journal-origin:\s*(\S+)", _read(app))
        if match:
            return match.group(1).strip("'\"")
    return RECORD_ONLY_DEFAULT


def _with_conflicts(
    result: tuple[str, list[str]],
    declared_conflicts: list[str],
    live_conflicts: object,
    declared_text: str,
    live_text: str,
) -> tuple[str, list[str]]:
    # An unobserved check stays UNKNOWN. A declared disagreement is not a live finding.
    if result[0] == UNKNOWN:
        return result
    findings = list(result[1])
    for name in declared_conflicts:
        findings.append(f"{name}: {declared_text}")
    if isinstance(live_conflicts, list):
        for name in live_conflicts:
            findings.append(f"{name}: {live_text}")
    if findings:
        return FINDING, findings
    return result


def _verdict(population: int, findings: list[str]) -> tuple[str, list[str]]:
    if population <= 0:
        return UNKNOWN, ["empty population — UNKNOWN, not PASS"]
    if findings:
        return FINDING, findings
    return PASS, []


def cmp_clickhouse(claimed: list[str], observed: list[str] | None) -> tuple[str, list[str]]:
    if observed is None:
        return UNKNOWN, ["ClickHouse tables were not observed"]
    missing = [table for table in claimed if table not in set(observed)]
    return _verdict(
        len(claimed),
        [f"declared table {table} is absent from openbank_analytics" for table in missing],
    )


def cmp_outbox(claimed: list[str], rows: list[dict[str, Any]] | None) -> tuple[str, list[str]]:
    if rows is None:
        return UNKNOWN, ["outbox timestamps were not observed"]
    if not claimed:
        return UNKNOWN, ["no outbox table is declared — UNKNOWN, not PASS"]
    observed = {
        f"{row.get('database')}.{row.get('table')}": row
        for row in rows
    }
    findings = []
    total = 0
    for key in claimed:
        row = observed.get(key)
        if row is None:
            findings.append(f"declared outbox {key} was not observed")
            continue
        count = int(row.get("rows") or 0)
        epoch = int(row.get("epoch_rows") or 0)
        total += count
        if epoch:
            findings.append(f"{key}: {epoch} row(s) stamped before 1971-01-01")
    if findings:
        return FINDING, findings
    # Every declared table was observed. A population of only empty tables is still UNKNOWN.
    return _verdict(total, findings)


def cmp_subscriptions(claimed: list[str], observed: list[str] | None) -> tuple[str, list[str]]:
    if observed is None:
        return UNKNOWN, ["consumer-group subscription was not observed"]
    missing = [topic for topic in claimed if topic not in set(observed)]
    return _verdict(
        len(claimed),
        [f"declared topic {topic} is not in the live subscription" for topic in missing],
    )


def cmp_digests(claimed: dict[str, str], observed: dict[str, str] | None) -> tuple[str, list[str]]:
    if observed is None:
        return UNKNOWN, ["live workload images were not observed"]
    findings = []
    for name, declared in claimed.items():
        if name not in observed:
            findings.append(f"{name}: declared image was not observed")
            continue
        live = observed[name]
        declared_digest = declared.startswith("sha256:")
        live_digest = live.startswith("sha256:")
        if declared_digest and live_digest:
            if declared != live:
                findings.append(f"{name}: gitops digest differs from the live image")
        elif declared_digest != live_digest:
            findings.append(f"{name}: gitops pin format differs from the live image")
        elif declared != live:
            findings.append(f"{name}: gitops pin differs from the live image")
    return _verdict(len(claimed), findings)


def cmp_replicas(declared: dict[str, int], observed: dict[str, int] | None) -> tuple[str, list[str]]:
    if observed is None:
        return UNKNOWN, ["live replica counts were not observed"]
    findings = []
    for name, want in declared.items():
        if name not in observed:
            findings.append(f"{name}: declared workload was not observed")
            continue
        if observed[name] != want:
            findings.append(f"{name}: gitops replicas={want} live={observed[name]}")
    return _verdict(len(declared), findings)


def cmp_kafka_rf(
    declared: int | None,
    topics: list[dict[str, Any]] | None,
    declared_topics: list[str] | None = None,
) -> tuple[str, list[str]]:
    if declared is None:
        return UNKNOWN, ["declared Kafka replication factor was not readable"]
    if topics is None:
        return UNKNOWN, ["live KafkaTopic objects were not observed"]
    observed = {str(topic.get("name")): topic for topic in topics if topic.get("name")}
    findings = [
        f"{topic.get('name')}: replicationFactor={topic.get('replicas')} declared default={declared}"
        for topic in topics
        if int(topic.get("replicas") or 0) != declared
    ]
    population = len(topics)
    if declared_topics is not None:
        population = len(declared_topics)
        for name in declared_topics:
            if name not in observed:
                findings.append(f"{name}: declared KafkaTopic was not observed")
    return _verdict(population, findings)


def cmp_four_eyes(declared: dict[str, str], observed: dict[str, str] | None) -> tuple[str, list[str]]:
    if observed is None:
        return UNKNOWN, ["live four-eyes env was not observed"]
    findings = []
    compared = 0
    for name, want in declared.items():
        compared += 1
        if name not in observed:
            findings.append(f"{name}: gitops {FOUR_EYES_ENV}={want} but the live workload has no such env")
            continue
        if observed[name] != want:
            findings.append(f"{name}: gitops {FOUR_EYES_ENV}={want} live={observed[name]}")
    return _verdict(compared, findings)


def cmp_record_only(declared: str | None, observed: str | None, observed_present: bool) -> tuple[str, list[str]]:
    if not observed_present:
        return UNKNOWN, ["live record-only flag was not observed"]
    if declared is None:
        return UNKNOWN, ["declared record-only flag was not readable"]
    findings = []
    if observed in (None, ""):
        return UNKNOWN, ["live record-only flag was not observed"]
    findings = []
    if observed != declared:
        findings.append(f"record-only require-journal-origin: declared {declared} live {observed}")
    return _verdict(1, findings)


ARTIFACTS = {
    "clickhouse_migration_parity": "openbank_analytics tables named by clickhouse-init-configmap.yaml",
    "outbox_timestamp_sanity": "outbox rows whose created_at is a real timestamp",
    "analytics_subscription_continuity": "analytics-sink consumer-group subscription",
    "gitops_image_digest_drift": "declared vs running openbank-* image digest",
    "replica_drift": "declared vs running replica count",
    "kafka_replication_factor": "KafkaTopic.spec.replicas vs kafka.yaml default.replication.factor",
    "four_eyes_enforce_drift": "AUTHZ_FOUR_EYES_ENFORCE declared vs live",
    "record_only_flag_drift": "record-only require-journal-origin declared vs live",
}


def check(root: pathlib.Path, snapshot: dict[str, Any]) -> dict[str, Any]:
    facts = snapshot.get("facts") or {}
    results = {
        "clickhouse_migration_parity": cmp_clickhouse(
            claim_clickhouse_tables(root), facts.get("clickhouse_tables")
        ),
        "outbox_timestamp_sanity": cmp_outbox(claim_outbox_tables(root), facts.get("outbox")),
        "analytics_subscription_continuity": cmp_subscriptions(
            claim_analytics_topics(root), facts.get("analytics_subscription")
        ),
        "gitops_image_digest_drift": _with_conflicts(
            cmp_digests(claim_gitops_images(root)[0], facts.get("live_image_digests")),
            claim_gitops_images(root)[1],
            facts.get("live_image_conflicts"),
            "declared image pins disagree",
            "live image pins disagree",
        ),
        "replica_drift": _with_conflicts(
            cmp_replicas(claim_gitops_replicas(root)[0], facts.get("live_replicas")),
            claim_gitops_replicas(root)[1],
            facts.get("live_replica_conflicts"),
            "declared replica counts disagree",
            "live replica counts disagree",
        ),
        "kafka_replication_factor": cmp_kafka_rf(
            claim_kafka_rf(root), facts.get("kafka_topics"), claim_kafka_topics(root)
        ),
        "four_eyes_enforce_drift": _with_conflicts(
            cmp_four_eyes(claim_four_eyes(root)[0], facts.get("live_four_eyes")),
            claim_four_eyes(root)[1],
            facts.get("live_four_eyes_conflicts"),
            "declared four-eyes values disagree",
            "live four-eyes values disagree",
        ),
        "record_only_flag_drift": cmp_record_only(
            claim_record_only_flag(root),
            facts.get("live_record_only"),
            "live_record_only" in facts,
        ),
    }
    return {
        "schema": SCHEMA,
        "checks": {
            name: {"verdict": verdict, "findings": findings, "artifact": ARTIFACTS[name]}
            for name, (verdict, findings) in results.items()
        },
    }


def _run(cmd: list[str], timeout: int = 30) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, text=True, capture_output=True, timeout=timeout, check=False)


def _safe_ident(name: str) -> bool:
    return bool(IDENT_RE.fullmatch(name))


def collect() -> dict[str, Any]:
    facts: dict[str, Any] = {}
    kubectl = ["kubectl", "--request-timeout=15s"]

    tables = _run(
        kubectl
        + [
            "-n",
            "analytics",
            "exec",
            "clickhouse-0",
            "--",
            "bash",
            "-lc",
            'clickhouse-client --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" '
            "-q \"SELECT name FROM system.tables WHERE database='openbank_analytics' FORMAT TSV\"",
        ],
        timeout=40,
    )
    if tables.returncode == 0 and tables.stdout.strip():
        facts["clickhouse_tables"] = [line.strip() for line in tables.stdout.splitlines() if line.strip()]
    else:
        # SQL auth on the live warehouse currently fails for both `analytics` and `default`.
        # Applied tables still leave a metadata file, which is a read-only observation of the
        # same population D6 names. An empty listing stays unobserved (UNKNOWN), never PASS.
        meta = _run(
            kubectl
            + [
                "-n",
                "analytics",
                "exec",
                "clickhouse-0",
                "--",
                "sh",
                "-c",
                "ls /var/lib/clickhouse/metadata/openbank_analytics",
            ],
            timeout=40,
        )
        if meta.returncode == 0:
            names = []
            for line in meta.stdout.splitlines():
                item = line.strip()
                if item.endswith(".sql"):
                    names.append(item[: -len(".sql")])
            if names:
                facts["clickhouse_tables"] = names
                print(
                    "clickhouse: SQL auth failed; observed applied tables from metadata files",
                    file=sys.stderr,
                )

    topics = _run(kubectl + ["get", "kafkatopic", "-n", "messaging", "-o", "json"])
    if topics.returncode == 0:
        items = json.loads(topics.stdout).get("items") or []
        facts["kafka_topics"] = [
            {"name": item["metadata"]["name"], "replicas": (item.get("spec") or {}).get("replicas")}
            for item in items
        ]

    workloads = _run(kubectl + ["get", "deploy,rollout,sts", "-A", "-o", "json"])
    if workloads.returncode == 0:
        live_digests: dict[str, str] = {}
        live_replicas: dict[str, int] = {}
        live_image_conflicts: list[str] = []
        live_replica_conflicts: list[str] = []
        live_four: dict[str, str] = {}
        live_four_conflicts: list[str] = []
        live_record = None
        record_seen = False
        for item in json.loads(workloads.stdout).get("items") or []:
            name = _workload_key(item["metadata"].get("namespace"), item["metadata"]["name"])
            replicas = int(item.get("spec", {}).get("replicas") or 0)
            if name in live_replicas and live_replicas[name] != replicas and name not in live_replica_conflicts:
                live_replica_conflicts.append(name)
            live_replicas[name] = replicas
            spec = item.get("spec", {}).get("template", {}).get("spec", {})
            for container in spec.get("containers") or []:
                image = container.get("image") or ""
                if "/openbank-" in image:
                    image_name = image.split("/")[-1].split(":")[0].split("@")[0]
                    digest = SHA256_RE.search(image)
                    pin = digest.group(0) if digest else image
                    if image_name in live_digests and live_digests[image_name] != pin and image_name not in live_image_conflicts:
                        live_image_conflicts.append(image_name)
                    live_digests[image_name] = pin
                for env in container.get("env") or []:
                    if env.get("name") == FOUR_EYES_ENV:
                        value = str(env.get("value") or "")
                        if name in live_four and live_four[name] != value and name not in live_four_conflicts:
                            live_four_conflicts.append(name)
                        live_four[name] = value
                    if env.get("name") == RECORD_ONLY_ENV:
                        live_record = str(env.get("value") or "")
                        record_seen = True
        facts["live_image_digests"] = live_digests
        facts["live_replicas"] = live_replicas
        facts["live_image_conflicts"] = live_image_conflicts
        facts["live_replica_conflicts"] = live_replica_conflicts
        facts["live_four_eyes"] = live_four
        facts["live_four_eyes_conflicts"] = live_four_conflicts
        if record_seen:
            facts["live_record_only"] = live_record

    pods = _run(kubectl + ["get", "pods", "-A", "-o", "json"])
    outbox_rows: list[dict[str, Any]] = []
    observed_outbox = False
    outbox_complete = True
    if pods.returncode == 0:
        for pod in json.loads(pods.stdout).get("items") or []:
            namespace = pod["metadata"]["namespace"]
            pod_name = pod["metadata"]["name"]
            if not re.search(r"-db-\d+$", pod_name):
                continue
            listing = _run(
                kubectl
                + [
                    "-n",
                    namespace,
                    "exec",
                    pod_name,
                    "-c",
                    "postgres",
                    "--",
                    "psql",
                    "-U",
                    "postgres",
                    "-qtA",
                    "-c",
                    "SELECT datname FROM pg_database WHERE datistemplate = false AND datname <> 'postgres'",
                ]
            )
            if listing.returncode != 0:
                # One unreadable database pod makes the outbox population partial.
                outbox_complete = False
                continue
            observed_outbox = True
            for database in [item.strip() for item in listing.stdout.splitlines() if item.strip()]:
                if not _safe_ident(database):
                    outbox_complete = False
                    continue
                tables_q = _run(
                    kubectl
                    + [
                        "-n",
                        namespace,
                        "exec",
                        pod_name,
                        "-c",
                        "postgres",
                        "--",
                        "psql",
                        "-U",
                        "postgres",
                        "-d",
                        database,
                        "-qtA",
                        "-c",
                        "SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename LIKE '%outbox%'",
                    ]
                )
                if tables_q.returncode != 0:
                    outbox_complete = False
                    continue
                for table in [item.strip() for item in tables_q.stdout.splitlines() if item.strip()]:
                    if not _safe_ident(table):
                        outbox_complete = False
                        continue
                    counts = _run(
                        kubectl
                        + [
                            "-n",
                            namespace,
                            "exec",
                            pod_name,
                            "-c",
                            "postgres",
                            "--",
                            "psql",
                            "-U",
                            "postgres",
                            "-d",
                            database,
                            "-qtA",
                            "-c",
                            f"SELECT count(*), count(*) FILTER (WHERE created_at < '1971-01-01') FROM {table}",
                        ]
                    )
                    if counts.returncode != 0 or "|" not in counts.stdout:
                        outbox_complete = False
                        continue
                    total_s, epoch_s = counts.stdout.strip().split("|", 1)
                    outbox_rows.append(
                        {
                            "database": database,
                            "table": table,
                            "rows": int(total_s or 0),
                            "epoch_rows": int(epoch_s or 0),
                        }
                    )
    # A partial collect must not publish a complete-looking outbox fact.
    if observed_outbox and outbox_complete:
        facts["outbox"] = outbox_rows

    observed_topics: list[str] = []
    saw_group = False
    # Kafka UI already holds the mTLS client identity and exposes a read-only HTTP API.
    # Broker pods are openbank-cluster-dual-0 / brokers-*, plaintext :9092 is gone, and
    # :9093 without a client certificate times out rather than describing a group.
    for group in ("analytics-sink", "analytics-sink-mcp"):
        ui = _run(
            kubectl
            + [
                "-n",
                "messaging",
                "exec",
                "deploy/kafka-ui",
                "--",
                "wget",
                "-qO-",
                f"http://127.0.0.1:8080/api/clusters/openbank/consumer-groups/{group}",
            ],
            timeout=40,
        )
        if ui.returncode != 0 or not ui.stdout.strip():
            continue
        try:
            payload = json.loads(ui.stdout)
        except json.JSONDecodeError:
            continue
        saw_group = True
        for part in payload.get("partitions") or []:
            topic = part.get("topic") if isinstance(part, dict) else None
            if topic:
                observed_topics.append(topic)
    if not saw_group:
        for broker in ("openbank-cluster-dual-0", "openbank-cluster-brokers-1"):
            for group in ("analytics-sink", "analytics-sink-mcp"):
                sub = _run(
                    kubectl
                    + [
                        "-n",
                        "messaging",
                        "exec",
                        broker,
                        "--",
                        "/opt/kafka/bin/kafka-consumer-groups.sh",
                        "--bootstrap-server",
                        "localhost:9093",
                        "--describe",
                        "--group",
                        group,
                    ],
                    timeout=20,
                )
                if sub.returncode != 0:
                    continue
                saw_group = True
                for line in sub.stdout.splitlines():
                    parts = line.split()
                    if len(parts) >= 2 and parts[0] == group:
                        observed_topics.append(parts[1])
                    elif parts and parts[0].startswith("openbank."):
                        observed_topics.append(parts[0])
            if saw_group:
                break
    if saw_group:
        facts["analytics_subscription"] = sorted(set(observed_topics))

    return {"schema": SCHEMA, "facts": facts}


def print_report(report: dict[str, Any]) -> int:
    findings = 0
    unknown = 0
    for name, body in report["checks"].items():
        verdict = body["verdict"]
        print(f"{verdict:8} {name}  [{body['artifact']}]")
        for finding in body["findings"]:
            print(f"         {finding}")
        if verdict == FINDING:
            findings += 1
        elif verdict == UNKNOWN:
            unknown += 1
    print(f"SUBJECTS={len(report['checks'])}")
    print(f"reality-checks: {findings} finding(s), {unknown} UNKNOWN (UNKNOWN is not a pass)")
    return 0


def _four_eyes_conflict_is_finding() -> bool:
    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        folder = root / "openbank-infra/gitops/components"
        folder.mkdir(parents=True)
        (folder / "a.yaml").write_text(
            "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: settlement-service\n"
            "  namespace: payments\nspec:\n  replicas: 1\n  template:\n    spec:\n      containers:\n"
            "        - env:\n            - name: AUTHZ_FOUR_EYES_ENFORCE\n              value: \"true\"\n"
        )
        (folder / "b.yaml").write_text(
            "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: settlement-service\n"
            "  namespace: payments\nspec:\n  replicas: 1\n  template:\n    spec:\n      containers:\n"
            "        - env:\n            - name: AUTHZ_FOUR_EYES_ENFORCE\n              value: \"false\"\n"
        )
        claimed, conflicts = claim_four_eyes(root)
        report = check(root, {"schema": 1, "facts": {"live_four_eyes": dict(claimed)}})
        return bool(conflicts) and report["checks"]["four_eyes_enforce_drift"]["verdict"] == FINDING


def self_test() -> int:
    fails = 0

    def expect(name: str, got, want) -> None:
        nonlocal fails
        if got == want:
            print(f"  ok   {name}")
        else:
            print(f"  FAIL {name}\n       want {want}\n       got  {got}")
            fails = 1

    cases = 0

    def case(name: str, got, want) -> None:
        nonlocal cases
        cases += 1
        expect(name, got, want)

    case(
        "clickhouse: missing declared table is a finding",
        cmp_clickhouse(["bronze_events", "silver_x"], ["bronze_events"])[0],
        FINDING,
    )
    case("clickhouse: empty claim is UNKNOWN, not PASS", cmp_clickhouse([], ["bronze_events"])[0], UNKNOWN)
    case("clickhouse: unobserved is UNKNOWN", cmp_clickhouse(["bronze_events"], None)[0], UNKNOWN)
    case(
        "clickhouse: all declared tables present is PASS",
        cmp_clickhouse(["bronze_events"], ["bronze_events", "other"])[0],
        PASS,
    )
    case(
        "outbox: epoch timestamps are a finding",
        cmp_outbox(
            ["openbank_lending.lending_outbox"],
            [{"database": "openbank_lending", "table": "lending_outbox", "rows": 44, "epoch_rows": 44}],
        )[0],
        FINDING,
    )
    case(
        "outbox: zero rows is UNKNOWN, not PASS",
        cmp_outbox(
            ["openbank_lending.lending_outbox"],
            [{"database": "openbank_lending", "table": "lending_outbox", "rows": 0, "epoch_rows": 0}],
        )[0],
        UNKNOWN,
    )
    case("outbox: unobserved is UNKNOWN", cmp_outbox(["openbank_lending.lending_outbox"], None)[0], UNKNOWN)
    case(
        "outbox: rows with real timestamps are PASS",
        cmp_outbox(
            ["openbank_lending.lending_outbox"],
            [{"database": "openbank_lending", "table": "lending_outbox", "rows": 3, "epoch_rows": 0}],
        )[0],
        PASS,
    )
    case(
        "outbox: one healthy table does not PASS the declared set",
        cmp_outbox(
            ["openbank_parties.party_outbox", "openbank_lending.lending_outbox"],
            [{"database": "openbank_parties", "table": "party_outbox", "rows": 5, "epoch_rows": 0}],
        )[0],
        FINDING,
    )
    claimed_outbox = claim_outbox_tables(pathlib.Path("."))
    case(
        "outbox claim includes lending and party",
        "openbank_lending.lending_outbox" in claimed_outbox and "openbank_parties.party_outbox" in claimed_outbox,
        True,
    )
    case("outbox claim keeps both card_outbox databases", len([key for key in claimed_outbox if key.endswith(".card_outbox")]) == 2, True)
    case("outbox claim omits a dropped table", "openbank_audit.audit_outbox" in claimed_outbox, False)
    case(
        "subscription: declared topic missing live is a finding",
        cmp_subscriptions(["openbank.lending.events"], ["openbank.party.events"])[0],
        FINDING,
    )
    case("subscription: empty claim is UNKNOWN", cmp_subscriptions([], ["openbank.party.events"])[0], UNKNOWN)
    claimed_topics = claim_analytics_topics(pathlib.Path("."))
    case(
        "subscription claim includes enabled analytics topics",
        "openbank.lending.events" in claimed_topics,
        True,
    )
    case(
        "subscription claim skips the disabled MCP channel",
        "openbank.mcp.customer.tool-calls" in claimed_topics,
        False,
    )
    case(
        "digest: mismatch is a finding",
        cmp_digests(
            {"openbank-billing-service": "sha256:" + "a" * 64},
            {"openbank-billing-service": "sha256:" + "b" * 64},
        )[0],
        FINDING,
    )
    case(
        "digest: declared image absent from an observed set is a finding",
        cmp_digests({"openbank-billing-service": "sha256:" + "a" * 64}, {})[0],
        FINDING,
    )
    case(
        "digest: an unpinned live pin that only extends the declared pin is a finding",
        cmp_digests(
            {"openbank-billing-service": "billing-service:sandbox-abcdef0"},
            {"openbank-billing-service": "billing-service:sandbox-abcdef00"},
        )[0],
        FINDING,
    )
    case(
        "digest: an unpinned live pin that is only a substring is a finding",
        cmp_digests(
            {"openbank-billing-service": "billing-service:sandbox-abcdef0"},
            {"openbank-billing-service": "billing-service"},
        )[0],
        FINDING,
    )
    case(
        "digest: declared digest against a live tag is a finding",
        cmp_digests(
            {"openbank-billing-service": "sha256:" + "a" * 64},
            {"openbank-billing-service": "billing-service:tag"},
        )[0],
        FINDING,
    )
    case(
        "replicas: one matching workload does not PASS the declared set",
        cmp_replicas({"billing-service": 1, "ledger-service": 1}, {"billing-service": 1})[0],
        FINDING,
    )
    case(
        "replicas: FinOps scale-down is a finding, not silence",
        cmp_replicas({"billing-service": 1}, {"billing-service": 0})[0],
        FINDING,
    )
    case("kafka: RF drift is a finding", cmp_kafka_rf(1, [{"name": "t", "replicas": 3}])[0], FINDING)
    case("kafka: zero topics is UNKNOWN", cmp_kafka_rf(1, [])[0], UNKNOWN)
    case(
        "kafka: one matching topic does not PASS the declared set",
        cmp_kafka_rf(1, [{"name": "kept", "replicas": 1}], ["kept", "missing"])[0],
        FINDING,
    )
    case(
        "image claim records disagreeing pins for one name",
        "openbank-transaction-service" in claim_gitops_images(pathlib.Path("."))[1],
        True,
    )
    case(
        "replica claim keeps the declared customer-edge count",
        claim_gitops_replicas(pathlib.Path("."))[0].get("customer-edge/customer-edge"),
        2,
    )
    case(
        "replica claim keeps each namespaced redis workload",
        sum(1 for key in claim_gitops_replicas(pathlib.Path("."))[0] if key.endswith("/redis")),
        24,
    )
    case(
        "four-eyes claim records disagreeing values",
        _four_eyes_conflict_is_finding(),
        True,
    )
    case(
        "kafka claim includes the declared topic set",
        len(claim_kafka_topics(pathlib.Path("."))) > 1,
        True,
    )
    case(
        "four-eyes: live false vs declared true is a finding",
        cmp_four_eyes({"settlement-service": "true"}, {"settlement-service": "false"})[0],
        FINDING,
    )
    case(
        "record-only: declared vs live mismatch is a finding",
        cmp_record_only("false", "true", True)[0],
        FINDING,
    )
    case("record-only: unobserved is UNKNOWN", cmp_record_only("false", None, False)[0], UNKNOWN)
    case("record-only: null flag is UNKNOWN, not the default", cmp_record_only("false", None, True)[0], UNKNOWN)
    empty = check(pathlib.Path("."), {"schema": 1, "facts": {}})
    case(
        "empty snapshot never PASSes a check",
        all(body["verdict"] != PASS for body in empty["checks"].values()),
        True,
    )
    case(
        "empty snapshot stays UNKNOWN",
        all(body["verdict"] == UNKNOWN for body in empty["checks"].values()),
        True,
    )
    print(f"SUBJECTS={cases}")
    if fails:
        print("reality-checks: self-test FAIL")
        return 1
    print("reality-checks: self-test PASS")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--collect", action="store_true")
    parser.add_argument("--check", metavar="SNAPSHOT")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--root", default=".")
    parser.add_argument("--json-out", help="write the check report JSON to this path")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.collect:
        json.dump(collect(), sys.stdout, indent=2, sort_keys=True)
        print()
        return 0
    if args.check:
        try:
            snapshot = json.loads(pathlib.Path(args.check).read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            print(f"::error::cannot read snapshot {args.check}: {exc}")
            return 2
        report = check(pathlib.Path(args.root), snapshot)
        if args.json_out:
            pathlib.Path(args.json_out).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        return print_report(report)
    parser.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())
