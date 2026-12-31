#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import gzip
import io
import hashlib
import importlib.util
import json
import unittest
import tempfile
import subprocess
import sys
from datetime import datetime, timezone, timedelta

import yaml
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("runtime_digest_rescan", Path(__file__).with_name("runtime-digest-rescan.py"))
rescan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rescan)


class PublicLogTest(unittest.TestCase):
    def test_only_fixed_categories_reach_the_public_failure_summary(self):
        command = ["crane", "manifest", "registry.invalid/private/example@sha256:" + "a" * 64]
        cases = [
            (b"UNAUTHORIZED: authentication required", "authentication required"),
            (b"unexpected status code 403 Forbidden", "access denied"),
            (b"MANIFEST_UNKNOWN: manifest unknown", "manifest unavailable"),
            (b"NAME_UNKNOWN: repository name not known", "repository unavailable"),
            (b"TOOMANYREQUESTS: slow down", "rate limited"),
            (b"503 Service Unavailable", "registry server error"),
            (b"x509: certificate error", "TLS error"),
            (b"lookup example.invalid: no such host", "DNS error"),
            (b"context deadline exceeded", "request timeout"),
            (b"connection reset by peer", "connection error"),
            (b"unrecognized response", "unclassified"),
            (b"", "unclassified"),
        ]
        private = (
            b"GET https://user:dummy@registry.invalid/repo?signature=hidden\n"
            b"Authorization: Bearer synthetic-value\n::warning::untrusted\xff"
        )
        for message, category in cases:
            with self.subTest(category=category):
                stderr = private + message + b": " + private if message else b""
                result = subprocess.CompletedProcess(command, 1, stdout=private, stderr=stderr)
                with (
                    patch.object(rescan.subprocess, "run", return_value=result) as invoke,
                    patch("sys.stdout", new_callable=io.StringIO) as out,
                    patch("sys.stderr", new_callable=io.StringIO) as err,
                    self.assertRaises(rescan.EvidenceError) as error,
                ):
                    rescan.run(command)
                invoke.assert_called_once_with(command, capture_output=True, timeout=600, check=False)
                self.assertEqual((out.getvalue(), err.getvalue()), ("", ""))
                self.assertEqual(str(error.exception), f"crane manifest failed with status 1 ({category})")

    def test_other_commands_keep_the_generic_error(self):
        command = ["other-tool", "manifest"]
        result = subprocess.CompletedProcess(command, 2, stdout=b"", stderr=b"DENIED: hidden")
        with patch.object(rescan.subprocess, "run", return_value=result), self.assertRaises(rescan.EvidenceError) as error:
            rescan.run(command)
        self.assertEqual(str(error.exception), "other-tool failed with status 2")


class RescanTest(unittest.TestCase):
    def test_digest_resolution_verifies_index_and_unique_platform_child(self):
        config = "sha256:" + "1" * 64
        child = json.dumps({"config": {"digest": config}, "layers": []}).encode()
        child_digest = "sha256:" + hashlib.sha256(child).hexdigest()
        index = json.dumps({"manifests": [{"digest": child_digest, "platform": {"os": "linux", "architecture": "arm64"}}]}).encode()
        index_digest = "sha256:" + hashlib.sha256(index).hexdigest()
        ref = "registry.invalid/repo@" + index_digest
        with patch.object(rescan, "run", side_effect=[index + b"\n", child]):
            selected, actual_config = rescan.resolve_manifest(ref, ("linux", "arm64"))
        self.assertEqual(selected, "registry.invalid/repo@" + child_digest)
        self.assertEqual(actual_config, config)
        with patch.object(rescan, "run", return_value=b"wrong bytes"):
            with self.assertRaises(rescan.EvidenceError):
                rescan.verified_manifest(ref)
        with patch.object(rescan, "run", return_value=index):
            with self.assertRaises(rescan.EvidenceError):
                rescan.resolve_manifest(ref, ("linux", "amd64"))

    def test_dedup_and_merge_preserve_complete_digest_evidence(self):
        ref = "registry.invalid/repo@sha256:" + "1" * 64
        node = {"metadata": {"name": "worker"}, "status": {"nodeInfo": {"operatingSystem": "linux", "architecture": "arm64"}}}
        pod = lambda name: {"metadata": {"namespace": "a", "name": name}, "spec": {"nodeName": "worker"}, "status": {
            "containerStatuses": [{"name": "app", "state": {"running": {}}, "imageID": ref}]}}
        findings = {"version": 1, "rows": [], "images": [], "titles": {}, "workloads": [], "allFindingIds": [], "generatedAt": rescan.utc_now()}
        pods = [pod("p1"), pod("p2")]
        candidates, unknown = rescan.candidate_counts(pods, [node], findings)
        self.assertEqual(candidates[(ref, ("linux", "arm64"))], 2)
        self.assertEqual(unknown, 0)
        report = {"Results": [{"Vulnerabilities": [{"VulnerabilityID": "CVE-2000-0001", "Severity": "LOW"},
                                                   {"VulnerabilityID": "CVE-2000-0002", "Severity": "HIGH", "PkgName": "pkg"}]}]}
        evidence = {"runtimeRef": ref, "platform": "linux/arm64", "scannedRef": ref,
                    "configDigest": "sha256:" + "2" * 64, "scannedAt": "2026-12-20T15:00:00Z",
                    "databaseUpdatedAt": "2026-12-20T14:00:00Z", "report": report}
        merged = rescan.merged_findings(findings, [evidence], pods, [node], live_inventory=True)
        self.assertEqual(merged["digestCoverage"], {"running": 2, "scanned": 2, "unknownDigest": 0,
                                                   "complete": True, "oldestReportAt": "2026-12-20T15:00:00Z", "liveInventory": True})
        self.assertEqual(len(merged["workloads"]), 2)
        self.assertEqual(merged["allFindingIds"], ["CVE-2000-0001", "CVE-2000-0002"])
        self.assertEqual(len(merged["rows"]), 1)

    def test_export_priority_and_cache_scope_freshness(self):
        now = datetime.now(timezone.utc)
        seen = rescan.utc_now()
        first = "registry.invalid/repo@sha256:" + "1" * 64
        second = "registry.invalid/repo@sha256:" + "2" * 64
        findings = {"version": 1, "generatedAt": seen, "rows": [["CVE-2000-0001"]], "runningImageInventory": [
            {"ref": first, "platform": "linux/arm64", "instances": 2, "priority": 2, "findingRows": [0]},
            {"ref": second, "platform": "linux/arm64", "instances": 9, "priority": 1}]}
        candidates = rescan.export_candidates(findings, now + timedelta(seconds=1), {"CVE-2000-0001"})
        self.assertEqual(candidates[0][0], first)
        cached = {"runtimeRef": first, "scannedRef": first, "platform": "linux/arm64", "scannedAt": seen,
                  "databaseUpdatedAt": seen, "configDigest": "sha256:" + "3" * 64, "report": {"Results": []}}
        cache = {"version": 1, "scans": [cached, {**cached, "runtimeRef": second, "platform": "linux/amd64"}]}
        valid = rescan.fresh_cache(cache, candidates, now=now + timedelta(seconds=1))
        self.assertEqual(list(valid), [(first, ("linux", "arm64"))])
        self.assertEqual(valid[(first, ("linux", "arm64"))]["instances"], 2)
        # A newer database renews evidence, it does not expire it. Age alone does.
        self.assertTrue(rescan.fresh_cache(cache, candidates, now=now + timedelta(hours=23)))
        self.assertFalse(rescan.fresh_cache(cache, candidates, now=now + timedelta(hours=25)))
        with self.assertRaises(rescan.EvidenceError):
            rescan.export_candidates(findings, now + timedelta(hours=4))

    def test_collector_merges_only_current_ref_platform_with_full_scan(self):
        root = Path(__file__).resolve().parents[2]
        manifest = root / "openbank-infra/gitops/components/infra-vuln-scanner/vuln-findings.yaml"
        source = next(doc["data"]["build.py"] for doc in yaml.safe_load_all(manifest.read_text())
                      if doc["metadata"]["name"] == "vuln-findings-script")
        collector = {}
        exec(source, collector)
        now = datetime.now(timezone.utc)
        seen = rescan.utc_now()
        first = "registry.invalid/repo@sha256:" + "1" * 64
        second = "registry.invalid/repo@sha256:" + "2" * 64
        record = {"runtimeRef": first, "scannedRef": first, "platform": "linux/arm64", "scannedAt": seen,
                  "databaseUpdatedAt": seen, "configDigest": "sha256:" + "3" * 64,
                  "report": {"Results": [{"Vulnerabilities": [{"VulnerabilityID": "CVE-2000-0001", "Severity": "LOW"}]}]}}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "cache.gz"
            path.write_bytes(gzip.compress(json.dumps({"version": 1, "scans": [record, {**record, "runtimeRef": second, "platform": "linux/amd64"}]}).encode()))
            cache, available = collector["read_exact_cache"](str(path), now + timedelta(seconds=1))
        a = (first, "linux/arm64", ("ns", "Pod", "a", "app"))
        b = (second, "linux/arm64", ("ns", "Pod", "b", "app"))
        inputs, exact = collector["merge_inputs"]([], [a, b], cache)
        result = collector["build"](inputs, seen)
        self.assertEqual(result["allFindingIds"], ["CVE-2000-0001"])
        coverage = collector["exact_coverage"]([a, b], exact, cache, available, now + timedelta(seconds=1))
        self.assertEqual(coverage["scanned"], 1)
        self.assertFalse(coverage["complete"])
        inventory = collector["runtime_inventory"]([a, b], result, {"ns/Pod/a": "internet"})
        self.assertEqual(inventory[0]["priority"], 0)
        self.assertEqual(inventory[1]["priority"], 1)
        self.assertTrue(collector["exact_coverage"]([a], exact, cache, available, now + timedelta(seconds=1))["complete"])

    def test_check_cache_fast_path_uses_private_export_only(self):
        ref = "registry.invalid/repo@sha256:" + "1" * 64
        now = rescan.utc_now()
        findings = {"version": 1, "generatedAt": now, "runningImageInventory": [
            {"ref": ref, "platform": "linux/arm64", "instances": 1, "priority": 0}]}
        record = {"runtimeRef": ref, "scannedRef": ref, "platform": "linux/arm64", "scannedAt": now,
                  "databaseUpdatedAt": now, "configDigest": "sha256:" + "2" * 64, "report": {"Results": []}}
        cache = {"version": 1, "lastDatabaseCheckAt": now, "scans": [record]}
        with tempfile.TemporaryDirectory() as tmp:
            export, previous = Path(tmp) / "export.gz", Path(tmp) / "cache.gz"
            export.write_bytes(gzip.compress(json.dumps(findings).encode()))
            previous.write_bytes(gzip.compress(json.dumps(cache).encode()))
            command = [sys.executable, str(Path(__file__).with_name("runtime-digest-rescan.py")), "--check-cache", "--findings", str(export)]
            self.assertEqual(subprocess.check_output(command, text=True).strip(), "true")
            self.assertEqual(subprocess.check_output(command + ["--cache-input", str(previous)], text=True).strip(), "false")
            # Still valid, but old enough to renew: the run must not wait for expiry.
            record["databaseUpdatedAt"] = (datetime.now(timezone.utc) - timedelta(hours=9)).strftime("%Y-%m-%dT%H:%M:%SZ")
            previous.write_bytes(gzip.compress(json.dumps(cache).encode()))
            self.assertEqual(subprocess.check_output(command + ["--cache-input", str(previous)], text=True).strip(), "true")

    def test_retry_rotates_recent_failures_without_losing_priority(self):
        now = datetime.now(timezone.utc)
        candidates = [(f"registry.invalid/repo@sha256:{index:064x}", ("linux", "arm64"), 1) for index in range(1, 5)]
        first, second, third, fourth = candidates
        attempts = [{"runtimeRef": first[0], "platform": "linux/arm64", "attemptedAt": now.isoformat()},
                    {"runtimeRef": second[0], "platform": "linux/arm64", "attemptedAt": (now - timedelta(hours=2)).isoformat()},
                    {"runtimeRef": "registry.invalid/repo@sha256:" + "a" * 64, "platform": "linux/arm64", "attemptedAt": now.isoformat()}]
        selected, retry = rescan.retry_candidates(candidates, {}, attempts, 2, now)
        self.assertEqual(selected, [second, third])
        self.assertEqual(set(retry), {first[:2], second[:2]})
        selected, retry = rescan.retry_candidates(candidates, {item[:2]: {"databaseUpdatedAt": now.isoformat()} for item in (second, third, fourth)}, attempts, 2, now)
        self.assertEqual(selected, [first])
        self.assertEqual(set(retry), {first[:2]})

    def test_renewal_takes_missing_then_oldest_and_rotates_failures(self):
        now = datetime.now(timezone.utc)
        candidates = [(f"registry.invalid/repo@sha256:{index:064x}", ("linux", "arm64"), 1) for index in range(1, 6)]
        recent, old, older, missing, failed = candidates
        ages = {recent: 1, old: 10, older: 20, failed: 22}
        valid = {item[:2]: {"databaseUpdatedAt": (now - timedelta(hours=age)).isoformat()} for item, age in ages.items()}
        attempts = [{"runtimeRef": failed[0], "platform": "linux/arm64", "attemptedAt": now.isoformat()}]
        selected, retry = rescan.retry_candidates(candidates, valid, attempts, 9, now, now - timedelta(minutes=30))
        self.assertEqual(selected, [missing, older, old, failed])
        self.assertEqual(set(retry), {failed[:2]})
        # The same database cannot renew anything, so an upstream pause causes no rescans.
        same = {item[:2]: {"databaseUpdatedAt": (now - timedelta(hours=10)).strftime("%Y-%m-%dT%H:%M:%SZ")} for item in candidates}
        updated = rescan.timestamp(same[recent[:2]]["databaseUpdatedAt"]) + timedelta(microseconds=500000)
        self.assertEqual(rescan.retry_candidates(candidates, same, [], 9, now, updated)[0], [])

    def test_complete_coverage_survives_every_database_release(self):
        """186 images, one 32-image batch an hour, a new database every six hours, for three days."""
        start = datetime(2026, 12, 21, tzinfo=timezone.utc)
        candidates = [(f"registry.invalid/repo@sha256:{index:064x}", ("linux", "arm64"), 1) for index in range(1, 187)]

        def record(candidate, now, database):
            return {"runtimeRef": candidate[0], "scannedRef": candidate[0], "platform": "linux/arm64",
                    "scannedAt": now.isoformat(), "databaseUpdatedAt": database.isoformat(),
                    "configDigest": "sha256:" + "2" * 64, "report": {"Results": []}}

        scans = {item[:2]: record(item, start, start) for item in candidates}
        for hour in range(1, 73):
            now, database = start + timedelta(hours=hour), start + timedelta(hours=hour // 6 * 6)
            valid = rescan.fresh_cache({"version": 1, "scans": list(scans.values())}, candidates, now=now)
            self.assertEqual(len(valid), len(candidates), f"coverage dropped at hour {hour}")
            selected, _ = rescan.retry_candidates(candidates, valid, [], 32, now, database)
            scans = {**valid, **{item[:2]: record(item, now, database) for item in selected}}

    def test_private_gzip_rejects_an_oversized_decompressed_object(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "cache.gz"
            path.write_bytes(gzip.compress(json.dumps({"data": "x" * 100}).encode()))
            with self.assertRaises(rescan.EvidenceError):
                rescan.read_private_gzip(path, limit=32)


if __name__ == "__main__":
    print(f"SUBJECTS={unittest.defaultTestLoader.loadTestsFromTestCase(RescanTest).countTestCases()}")
    unittest.main()
