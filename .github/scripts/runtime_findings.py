#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Read the ADR-0408 runtime findings export that the vuln-findings CronJob writes.

The private export and bounded admin-UI ConfigMap projection come from the same collector.
The full version-1 export also carries all-severity IDs and exact scan coverage:
 generatedAt, workloads, delta-coded image findings, rows of
(CVE, resource, severity, score, fixedVersion).

A missing, unreadable, empty, future-dated or stale file is not an empty estate.
Callers that require the export must fail closed. Age limit is 3 hours, matching
the posture page: the job is hourly, so one missed run is still usable and two
missed runs are not.

Usage:
  runtime_findings.py --self-test
  runtime_findings.py --print-queue PATH
"""
from __future__ import annotations

import argparse
import gzip
import json
import re
import sys
import tempfile
import zlib
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

MAX_AGE_SECONDS = 3 * 60 * 60
FUTURE_SKEW_SECONDS = 5 * 60
RANK = {"Critical": 4, "High": 3, "Medium": 2, "Low": 1, "Unknown": 0}
# Trivy may emit CVE, GHSA, Go advisories and vendor-native vulnerability IDs.
# Fail malformed tokens, rather than losing all findings when a valid vendor ID appears.
VULNERABILITY_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{1,127}$")


class FindingsError(Exception):
    """The export cannot be trusted as a picture of the running estate."""


@dataclass(frozen=True)
class Finding:
    cve: str
    severity: str
    score: float | None
    fixed_version: str
    images: tuple[str, ...]


def valid_vulnerability_id(value: object) -> bool:
    return isinstance(value, str) and VULNERABILITY_ID.fullmatch(value) is not None


def _parse_time(value: str) -> datetime:
    try:
        return datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    except (TypeError, ValueError) as exc:
        raise FindingsError(f"generatedAt is not UTC: {value!r}") from exc


def load_snapshot(path: str | Path, now: datetime | None = None) -> tuple[dict[str, Finding], datetime | None, set[str]]:
    """CVE -> worst finding. Raises FindingsError when the file is not usable."""
    now = now or datetime.now(timezone.utc)
    try:
        source = Path(path)
        if source.stat().st_size > 10_000_000:
            raise FindingsError("findings export exceeds compressed size limit")
        with gzip.open(source, "rb") as stream:
            raw = stream.read(50_000_001)
        if len(raw) > 50_000_000:
            raise FindingsError("findings export exceeds decompressed size limit")
        doc = json.loads(raw)
    except (OSError, EOFError, gzip.BadGzipFile, zlib.error, json.JSONDecodeError, UnicodeDecodeError) as exc:
        raise FindingsError(f"cannot read findings export: {type(exc).__name__}") from exc
    if not isinstance(doc, dict) or doc.get("version") != 1:
        raise FindingsError("findings export is not version 1")
    generated = _parse_time(doc.get("generatedAt"))
    age = (now - generated).total_seconds()
    if age < -FUTURE_SKEW_SECONDS:
        raise FindingsError("findings export is dated in the future")
    if age > MAX_AGE_SECONDS:
        raise FindingsError(f"findings export is {int(age)}s old, older than {MAX_AGE_SECONDS}s")
    workloads = doc.get("workloads")
    rows = doc.get("rows")
    images = doc.get("images")
    if not isinstance(workloads, list) or not workloads:
        raise FindingsError("findings export has no workloads")
    if not isinstance(rows, list) or not isinstance(images, list):
        raise FindingsError("findings export is missing rows or images")

    worst: dict[str, Finding] = {}
    seen_images: dict[str, set[str]] = {}
    try:
        for workload in workloads:
            index = workload[3]
            image = images[index]["image"]
            label = f"{image[1]}:{image[2]}" if image[2] else str(image[1])
            cursor = 0
            steps = images[index]["findings"]
            if not isinstance(steps, list):
                raise FindingsError("findings export image findings are not a list")
            for step in steps:
                # Delta coding starts at 0. A negative or non-integer step would
                # wrap through rows[-1] and attribute a different finding.
                if isinstance(step, bool) or not isinstance(step, int) or step < 0:
                    raise FindingsError("findings export delta is not a non-negative integer")
                cursor += step
                if cursor >= len(rows):
                    raise FindingsError("findings export delta points past the row table")
                cve, _resource, severity, score, fixed = rows[cursor]
                if not valid_vulnerability_id(cve):
                    raise FindingsError("findings export vulnerability identifier is malformed")
                seen_images.setdefault(cve, set()).add(label)
                if isinstance(score, bool) or score is None:
                    score_n = None
                elif isinstance(score, (int, float)):
                    score_n = float(score)
                else:
                    score_n = None
                current = worst.get(cve)
                candidate = Finding(cve, str(severity), score_n, str(fixed or ""), ())
                if current is None or _worse(candidate, current):
                    worst[cve] = candidate
                elif current is not None and not current.fixed_version and fixed:
                    worst[cve] = Finding(cve, current.severity, current.score, str(fixed), ())
    except (IndexError, KeyError, TypeError, ValueError) as exc:
        raise FindingsError(f"findings export row is malformed: {type(exc).__name__}") from exc

    all_ids = doc.get("allFindingIds")
    all_ids_valid = (isinstance(all_ids, list) and all(valid_vulnerability_id(item) for item in all_ids)
                     and set(worst).issubset(all_ids))
    coverage = doc.get("exactScanCoverage")
    complete = (all_ids_valid and isinstance(coverage, dict) and coverage.get("complete") is True
                and type(coverage.get("running")) is int and coverage["running"] > 0
                and coverage.get("scanned") == coverage["running"]
                and coverage.get("unknownIdentity") == 0)
    try:
        verified_since = _parse_time(coverage.get("oldestReportAt")) if complete else None
        database_since = _parse_time(coverage.get("oldestDatabaseUpdatedAt")) if complete else None
        if verified_since is not None and (verified_since > generated or database_since > verified_since
                                           or (now - database_since).total_seconds() > 24 * 60 * 60):
            verified_since = None
    except FindingsError:
        verified_since = None
    return ({
        cve: Finding(item.cve, item.severity, item.score, item.fixed_version, tuple(sorted(seen_images.get(cve, ()))))
        for cve, item in worst.items()
    }, verified_since, set(all_ids) if all_ids_valid else set(worst))


def load(path: str | Path, now: datetime | None = None) -> dict[str, Finding]:
    return load_snapshot(path, now)[0]


def _queue_rank(finding: Finding) -> tuple[int, float]:
    """Worst finding for one CVE. Unrated CVSS >= 7 outranks Medium.

    The weekly queue opens Critical, High, and an unrated finding whose score is
    at least 7. Ranking Unknown below Medium would keep the Medium copy and drop
    that unrated finding from the queue.
    """
    rank = RANK.get(finding.severity, -1)
    if finding.severity == "Unknown" and finding.score is not None and finding.score >= 7:
        rank = max(rank, RANK["High"])
    score = finding.score if finding.score is not None else -1.0
    return rank, score


def _worse(candidate: Finding, current: Finding) -> bool:
    return _queue_rank(candidate) > _queue_rank(current)


def needs_triage(finding: Finding, kev: set[str]) -> bool:
    """Critical, High, any KEV, and an unrated finding whose CVSS is at least High.

    Medium stays off this queue. The 2026-12-19 sandbox export held about a thousand
    Medium CVEs; opening them in one weekly run would miss the job timeout and bury
    the KEV and Critical clocks this slice exists to start.
    """
    if finding.cve in kev:
        return True
    if finding.severity in {"Critical", "High"}:
        return True
    if finding.severity == "Unknown" and finding.score is not None and finding.score >= 7:
        return True
    return False


def triage_queue(findings: dict[str, Finding], kev: set[str], kev_only: bool = False) -> dict[str, list[str]]:
    out: dict[str, list[str]] = {}
    for cve, finding in findings.items():
        if kev_only and cve not in kev:
            continue
        if not kev_only and not needs_triage(finding, kev):
            continue
        if kev_only and not needs_triage(finding, kev):
            continue
        out[cve] = list(finding.images)
    return out


def _fixture(generated_at: str) -> bytes:
    doc = {
        "version": 1,
        "generatedAt": generated_at,
        "workloads": [["payments", "Deployment", "api", 0, "app"]],
        "rows": [
            ["CVE-2026-1000", "openssl", "Critical", 9.8, "3.0.1"],
            ["CVE-2026-1001", "zlib", "High", 7.5, ""],
            ["CVE-2026-1002", "jquery", "Medium", 6.1, "3.5.0"],
            ["CVE-2026-1003", "lib", "Unknown", 8.8, "1.2.3"],
            ["CVE-2026-1004", "lib", "Unknown", None, ""],
            ["CVE-2026-1005", "lib", "Medium", 5.0, ""],
            ["GHSA-xxxx-yyyy-zzzz", "lib", "High", 8.1, ""],
        ],
        "images": [{"image": ["ghcr.io", "example/api", "1", "sha256:abc"], "findings": [0, 1, 1, 1, 1, 1, 1]}],
        "titles": {},
    }
    return gzip.compress(json.dumps(doc).encode())


def self_test() -> int:
    now = datetime(2026, 12, 19, 16, 0, tzinfo=timezone.utc)
    fresh = "2026-12-19T15:25:07Z"
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "findings.json.gz"
        path.write_bytes(_fixture(fresh))
        findings, complete, present = load_snapshot(path, now)
        assert not complete  # legacy exports cannot prove closure
        doc = json.loads(gzip.decompress(path.read_bytes()))
        doc["allFindingIds"] = list(findings) + ["CVE-2026-9000", "GO-2026-9000"]
        doc["exactScanCoverage"] = {"running": 2, "scanned": 2, "unknownIdentity": 0, "complete": True, "oldestReportAt": fresh, "oldestDatabaseUpdatedAt": fresh}
        path.write_bytes(gzip.compress(json.dumps(doc).encode()))
        assert load_snapshot(path, now)[1] == _parse_time(fresh)
        assert "CVE-2026-9000" in load_snapshot(path, now)[2]
        assert "GO-2026-9000" in load_snapshot(path, now)[2]
        assert not valid_vulnerability_id("invalid whitespace")
        doc["exactScanCoverage"]["scanned"] = 1
        path.write_bytes(gzip.compress(json.dumps(doc).encode()))
        assert not load_snapshot(path, now)[1]
        kev = {"CVE-2026-1002"}
        queue = triage_queue(findings, kev)
        expect = {"CVE-2026-1000", "CVE-2026-1001", "CVE-2026-1002", "CVE-2026-1003", "GHSA-xxxx-yyyy-zzzz"}
        if set(queue) != expect:
            print(f"self-test FAIL: queue {sorted(queue)} != {sorted(expect)}")
            return 1
        if queue["CVE-2026-1000"] != ["example/api:1"]:
            print(f"self-test FAIL: image label {queue['CVE-2026-1000']}")
            return 1
        hourly = triage_queue(findings, kev, kev_only=True)
        if set(hourly) != {"CVE-2026-1002"}:
            print(f"self-test FAIL: hourly queue {sorted(hourly)}")
            return 1

        stale = Path(tmp) / "stale.json.gz"
        stale.write_bytes(_fixture("2026-12-19T12:00:00Z"))
        try:
            load(stale, now)
        except FindingsError:
            pass
        else:
            print("self-test FAIL: stale export was accepted")
            return 1

        bad = Path(tmp) / "bad.json.gz"
        bad.write_bytes(b"not-gzip")
        try:
            load(bad, now)
        except FindingsError:
            pass
        else:
            print("self-test FAIL: unreadable export was accepted")
            return 1

        empty = Path(tmp) / "empty.json.gz"
        empty.write_bytes(gzip.compress(json.dumps({
            "version": 1, "generatedAt": fresh, "workloads": [], "rows": [], "images": [],
        }).encode()))
        try:
            load(empty, now)
        except FindingsError:
            pass
        else:
            print("self-test FAIL: empty export was accepted")
            return 1

        wrapped = Path(tmp) / "wrapped.json.gz"
        doc = json.loads(gzip.decompress(_fixture(fresh)))
        doc["images"][0]["findings"] = [-1]
        wrapped.write_bytes(gzip.compress(json.dumps(doc).encode()))
        try:
            load(wrapped, now)
        except FindingsError:
            pass
        else:
            print("self-test FAIL: a negative delta was accepted")
            return 1

        corrupt = Path(tmp) / "corrupt.json.gz"
        corrupt.write_bytes(b"\x1f\x8b\x08\x00xxxx")
        try:
            load(corrupt, now)
        except FindingsError:
            pass
        else:
            print("self-test FAIL: a truncated gzip was accepted")
            return 1

        def collapsed(rows: list[list[object]]) -> Finding:
            path = Path(tmp) / "collapse.json.gz"
            doc = {
                "version": 1,
                "generatedAt": fresh,
                "workloads": [["payments", "Deployment", "api", 0, "app"]],
                "rows": rows,
                "images": [{"image": ["ghcr.io", "example/api", "1", "sha256:abc"], "findings": [0] + [1] * (len(rows) - 1)}],
            }
            path.write_bytes(gzip.compress(json.dumps(doc).encode()))
            return load(path, now)["CVE-2026-2000"]

        kept = collapsed([
            ["CVE-2026-2000", "lib", "Unknown", 5.0, ""],
            ["CVE-2026-2000", "lib", "Unknown", 8.8, ""],
        ])
        if kept.score != 8.8 or "CVE-2026-2000" not in triage_queue({"CVE-2026-2000": kept}, set()):
            print(f"self-test FAIL: unrated 8.8 lost to unrated 5.0 ({kept})")
            return 1
        kept = collapsed([
            ["CVE-2026-2000", "lib", "Unknown", None, ""],
            ["CVE-2026-2000", "lib", "Unknown", 8.8, ""],
        ])
        if kept.score != 8.8:
            print(f"self-test FAIL: unrated 8.8 lost to an unscored copy ({kept})")
            return 1
        for rows in (
            [
                ["CVE-2026-2000", "lib", "Medium", 5.0, ""],
                ["CVE-2026-2000", "lib", "Unknown", 9.1, ""],
            ],
            [
                ["CVE-2026-2000", "lib", "Unknown", 9.1, ""],
                ["CVE-2026-2000", "lib", "Medium", 5.0, ""],
            ],
        ):
            kept = collapsed(rows)
            if kept.severity != "Unknown" or kept.score != 9.1:
                print(f"self-test FAIL: unrated 9.1 lost to Medium ({kept})")
                return 1
            if "CVE-2026-2000" not in triage_queue({"CVE-2026-2000": kept}, set()):
                print("self-test FAIL: unrated 9.1 was not queued")
                return 1
    print("self-test ok: runtime findings parser")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--print-queue")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.print_queue:
        findings = load(args.print_queue)
        queue = triage_queue(findings, set())
        print(json.dumps({"findings": len(findings), "queued": len(queue)}, sort_keys=True))
        return 0
    parser.error("choose --self-test or --print-queue")
    return 2


if __name__ == "__main__":
    sys.exit(main())
