#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import hashlib
import importlib.util
import json
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("runtime_digest_rescan", Path(__file__).with_name("runtime-digest-rescan.py"))
rescan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rescan)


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


if __name__ == "__main__":
    print(f"SUBJECTS={unittest.defaultTestLoader.loadTestsFromTestCase(RescanTest).countTestCases()}")
    unittest.main()
