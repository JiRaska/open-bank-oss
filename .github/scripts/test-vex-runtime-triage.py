#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Regression fixtures for the public lifecycle store and restricted runtime data."""
import importlib.util
import io
import os
import time
import unittest
import urllib.error
from datetime import datetime, timezone, timedelta
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("triage", Path(__file__).with_name("vex-triage.py"))
triage = importlib.util.module_from_spec(spec)
spec.loader.exec_module(triage)


class RuntimeTriageTest(unittest.TestCase):
    @patch.dict(os.environ, {"RUNTIME_TRIAGE_HMAC_KEY": "synthetic-test-secret-000000000000"})
    def test_opaque_identity_and_no_finding_disclosure(self):
        cve = "CVE-2000-0001"
        images = ["private/example"]
        kev = {cve: "2026-01-01"}
        ticket = triage.runtime_ticket(cve)
        self.assertNotIn(cve, ticket)
        mapped, kev_tickets = triage.runtime_keys({cve: images}, {}, {}, kev)
        self.assertEqual(mapped[cve], ticket)
        self.assertEqual(kev_tickets[ticket], kev[cve])
        self.assertEqual(triage.runtime_keys({cve: images}, {cve: {}}, {}, kev)[0][cve], cve)
        self.assertEqual(triage.runtime_keys({cve: images}, {}, {cve: ["release"]}, kev)[0][cve], cve)
        self.assertEqual(triage.runtime_keys({cve: images}, {ticket: {}}, {cve: ["release"]}, kev)[0][cve], ticket)
        with patch.object(triage, "gh") as gh:
            triage.open_issue(cve, images, "critical", kev[cve], False, True, ticket=ticket)
            request = gh.call_args.args[2]
        self.assertEqual(request["title"], f"VEX triage: {ticket}")
        self.assertNotIn(cve, str(request))
        self.assertNotIn(images[0], str(request))

    @patch.dict(os.environ, {"RUNTIME_TRIAGE_HMAC_KEY": "synthetic-test-secret-000000000000", "RUNTIME_FINDINGS_REQUIRED": "true"})
    def test_incomplete_coverage_keeps_clock_open(self):
        cve = "CVE-2000-0001"
        ticket = triage.runtime_ticket(cve)
        issue = {"number": 1, "body": triage.RUNTIME_MARK, "created_at": "2026-01-01T00:00:00Z", "labels": [{"name": "severity:critical"}]}
        with patch.multiple(triage, TOKEN="test", triage_queue=lambda: ({}, True, {"with_bundle": [], "cve": {}}), open_triage_issues=lambda: {ticket: issue},
                            kev_catalog=lambda: {"CVE-2000-0002": "2026-01-01"}, sla_days=lambda: {"critical": 7, "high": 30},
                            load_runtime_queue=lambda *_, **__: ({}, None, set(), {})), patch.object(triage, "gh") as gh:
            self.assertEqual(triage.main(), 1)
            gh.assert_not_called()

    def test_verified_awareness_duration_requires_bot_and_actual_close(self):
        issue = {"created_at": "2026-12-20T14:00:00Z", "closed_at": "2026-12-20T15:00:01Z"}
        aware = datetime(2026, 12, 20, 15, 0, tzinfo=timezone.utc)
        oldest = datetime(2026, 12, 20, 14, 30, tzinfo=timezone.utc)
        comment = {"user": {"login": "github-actions[bot]"}, "created_at": "2026-12-20T15:00:00Z",
                   "body": triage.verified_comment(aware, oldest)}
        self.assertEqual(triage.verified_duration(issue, [comment]), 3600)
        self.assertIsNone(triage.verified_duration(issue, [{**comment, "user": {"login": "human"}}]))
        self.assertIsNone(triage.verified_duration({**issue, "closed_at": "2026-12-20T16:00:00Z"}, [comment]))

    def test_release_disposition_requires_original_signed_scope_and_keeps_runtime_independent(self):
        issue = {"number": 1, "body": "`CVE-2000-0001` is `under_investigation` in the latest release VEX of: `a`, `b`.\n\n"}
        inventory = {"with_bundle": ["a", "b"], "cve": {"CVE-2000-0001": {"a": "fixed", "b": "affected"}}}
        self.assertEqual(triage.release_disposition("CVE-2000-0001", issue, inventory), {"a": "fixed", "b": "affected"})
        self.assertIsNone(triage.release_disposition("CVE-2000-0001", issue, {**inventory, "with_bundle": ["a"]}))
        self.assertIsNone(triage.release_disposition("CVE-2000-0001", {**issue, "body": issue["body"].replace("`b`", "`b` and 1 more")}, inventory))
        with patch.object(triage, "gh") as gh:
            self.assertTrue(triage.record_release_disposition("CVE-2000-0001", issue, inventory, datetime.now(timezone.utc), False))
            self.assertIn(triage.RELEASE_DISPOSITION_MARK, gh.call_args.args[2]["body"])
            self.assertIn("remediation obligation", gh.call_args.args[2]["body"])
            self.assertEqual(gh.call_args.args[1], "POST")

    def test_rate_rejection_retries_with_requested_delay_and_paces_mutations(self):
        error = urllib.error.HTTPError("https://example.invalid", 429, "rate limited", {"Retry-After": "3"},
                                       io.BytesIO(b'{"message":"secondary rate limit"}'))
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=None), \
                patch.object(triage.urllib.request, "urlopen", side_effect=[error, io.BytesIO(b'{}'), io.BytesIO(b'{}')]) as opener, \
                patch.object(triage.time, "monotonic", side_effect=[0, 3, 3, 3.2, 4.1]), \
                patch.object(triage.time, "sleep") as slept:
            self.assertEqual(triage.gh("https://example.invalid", "POST", {}), {})
            self.assertEqual(triage.gh("https://example.invalid", "PATCH", {}), {})
            self.assertEqual(opener.call_count, 3)
            self.assertEqual(triage._write_count, 2)
            self.assertEqual(slept.call_args_list[0].args, (3,))
            self.assertAlmostEqual(slept.call_args_list[1].args[0], 0.9)

    def test_non_rate_forbidden_is_not_retried_and_budget_blocks_mutations(self):
        error = urllib.error.HTTPError("https://example.invalid", 403, "Forbidden", {}, io.BytesIO(b'{"message":"forbidden"}'))
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=None), \
                patch.object(triage.urllib.request, "urlopen", side_effect=error) as opener, \
                patch.object(triage.time, "sleep") as slept:
            with self.assertRaises(urllib.error.HTTPError):
                triage.gh("https://example.invalid", "POST", {})
            opener.assert_called_once()
            slept.assert_not_called()
        with patch.multiple(triage, _write_count=triage.MAX_WRITES_PER_RUN, _last_mutation_attempt=None, _api_deadline=None), \
                patch.object(triage.urllib.request, "urlopen") as opener:
            with self.assertRaisesRegex(RuntimeError, "budget exhausted"):
                triage.gh("https://example.invalid", "POST", {})
            opener.assert_not_called()

    def test_rate_delay_cannot_overrun_run_api_deadline(self):
        error = urllib.error.HTTPError("https://example.invalid", 429, "rate limited", {"Retry-After": "120"}, io.BytesIO(b''))
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=time.monotonic() + 10), \
                patch.object(triage.urllib.request, "urlopen", side_effect=error) as opener, \
                patch.object(triage.time, "sleep") as slept:
            with self.assertRaises(urllib.error.HTTPError):
                triage.gh("https://example.invalid", "POST", {})
            opener.assert_called_once()
            slept.assert_not_called()

    def test_rate_rejected_closure_patch_does_not_wait(self):
        error = urllib.error.HTTPError("https://example.invalid", 429, "rate limited", {"Retry-After": "120"}, io.BytesIO(b''))
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=None), \
                patch.object(triage.urllib.request, "urlopen", side_effect=error) as opener, \
                patch.object(triage.time, "sleep") as slept:
            with self.assertRaises(urllib.error.HTTPError):
                triage.gh("https://example.invalid", "PATCH", {"state": "closed"}, retry_rate_limits=False)
            opener.assert_called_once()
            slept.assert_not_called()

    def test_kev_escalation_comment_precedes_label_and_is_reused_after_ambiguous_patch(self):
        cve = "CVE-2000-0001"
        base = {"number": 1, "labels": [{"name": "severity:high"}], "comments": 0}
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=None), patch.object(triage, "gh") as gh:
            self.assertEqual(triage.escalate_newly_kev({cve: dict(base)}, {cve: "2026-01-01"}, {"critical": 7, "high": 30}, False), 1)
            self.assertEqual([call.args[1] for call in gh.call_args_list], ["POST", "PATCH"])
            body = gh.call_args_list[0].args[2]["body"]
            self.assertIn(triage.KEV_ESCALATION_MARKER, body)
        comment = {"user": {"login": "github-actions[bot]"}, "body": body}
        with patch.multiple(triage, _write_count=0, _last_mutation_attempt=None, _api_deadline=None), \
                patch.object(triage, "gh", side_effect=[[comment], {}]) as gh:
            self.assertEqual(triage.escalate_newly_kev({cve: {**base, "comments": 1}}, {cve: "2026-01-01"}, {"critical": 7, "high": 30}, False), 1)
            self.assertEqual(len(gh.call_args_list), 2)
            self.assertEqual(gh.call_args_list[1].args[1], "PATCH")

    @patch.dict(os.environ, {"RUNTIME_TRIAGE_HMAC_KEY": "synthetic-test-secret-000000000000", "RUNTIME_FINDINGS_REQUIRED": "true"})
    def test_recent_verified_comment_is_reused_for_resumed_closure(self):
        ticket = triage.runtime_ticket("CVE-2000-0001")
        now = datetime.now(timezone.utc)
        oldest = now - timedelta(minutes=5)
        verified = now - timedelta(minutes=2)
        issue = {"number": 1, "created_at": triage.utc_text(now - timedelta(hours=1)), "comments": 1,
                 "body": triage.RUNTIME_MARK, "labels": [{"name": "severity:high"}]}
        comment = {"user": {"login": "github-actions[bot]"}, "created_at": triage.utc_text(verified),
                   "body": triage.verified_comment(verified, oldest)}
        with patch.multiple(triage, TOKEN="test", triage_queue=lambda: ({}, True, {"with_bundle": [], "cve": {}}),
                            open_triage_issues=lambda: {ticket: issue}, kev_catalog=lambda: {"CVE-2000-0002": "2026-01-01"},
                            sla_days=lambda: {"critical": 7, "high": 30},
                            load_runtime_queue=lambda *_, **__: ({}, oldest, set(), {})), \
                patch.object(triage, "gh", side_effect=[[comment], {}]) as gh:
            self.assertEqual(triage.main(), 0)
            self.assertEqual(len(gh.call_args_list), 2)
            self.assertEqual(gh.call_args_list[-1].args[1:3], ("PATCH", {"state": "closed"}))
            self.assertFalse(gh.call_args_list[-1].kwargs["retry_rate_limits"])

    @patch.dict(os.environ, {"RUNTIME_TRIAGE_HMAC_KEY": "synthetic-test-secret-000000000000", "RUNTIME_FINDINGS_REQUIRED": "true"})
    def test_budget_reserves_verified_closure_and_resumes_by_opaque_identity(self):
        urgent, critical, high = ("CVE-2000-0001", "CVE-2000-0002", "CVE-2000-0003")
        absent = triage.runtime_ticket("CVE-2000-0004")
        findings = {cve: ["private/example"] for cve in (urgent, critical, high)}
        now = datetime.now(timezone.utc)
        issues = {absent: {"number": 1, "body": triage.RUNTIME_MARK, "created_at": "2026-01-01T00:00:00Z", "labels": [{"name": "severity:high"}]}}
        opened = []
        closed = []

        def mutate(url, method="GET", body=None, **_kwargs):
            triage._write_count += 1
            if method == "POST" and url.endswith("/issues"):
                key = body["title"].split()[-1]
                self.assertNotIn(key, issues)
                opened.append(key)
                issues[key] = {"number": len(issues) + 1, "body": body["body"], "created_at": triage.utc_text(now),
                               "labels": [{"name": label} for label in body["labels"]]}
            if method == "PATCH" and body.get("state") == "closed":
                closed.append(absent)
                issues.pop(absent)
            return {}

        with patch.multiple(triage, TOKEN="test", MAX_WRITES_PER_RUN=4, CLOSURE_RESERVE=2,
                            triage_queue=lambda: ({}, True, {"with_bundle": [], "cve": {}}),
                            open_triage_issues=lambda: dict(issues), kev_catalog=lambda: {urgent: "2026-01-01"},
                            sla_days=lambda: {"critical": 7, "high": 30},
                            load_runtime_queue=lambda *_, **__: (findings, now, set(findings), {urgent: "high", critical: "critical", high: "high"})), \
                patch.object(triage, "gh", side_effect=mutate):
            self.assertEqual(triage.main(), 0)
            self.assertEqual(opened, [triage.runtime_ticket(urgent), triage.runtime_ticket(critical)])
            self.assertEqual(closed, [absent])
            self.assertEqual(triage._write_count, 4)
            self.assertEqual(triage._deferred["creation"], 1)
            self.assertEqual(triage.main(), 0)
            self.assertEqual(opened, [triage.runtime_ticket(urgent), triage.runtime_ticket(critical), triage.runtime_ticket(high)])
            self.assertEqual(triage._write_count, 1)
            self.assertFalse(triage._deferred)

    @patch.dict(os.environ, {"RUNTIME_TRIAGE_HMAC_KEY": "synthetic-test-secret-000000000000", "RUNTIME_FINDINGS_REQUIRED": "true"})
    def test_runtime_queue_prioritizes_kev_then_critical_without_osv_roundtrips(self):
        high, critical, kev = "CVE-2000-0001", "CVE-2000-0002", "CVE-2000-0003"
        findings = {high: ["private/example"], critical: ["private/example"], kev: ["private/example"]}
        with patch.multiple(triage, TOKEN="test", triage_queue=lambda: ({}, True, {"with_bundle": [], "cve": {}}),
                            open_triage_issues=lambda: {}, kev_catalog=lambda: {kev: "2026-01-01"},
                            sla_days=lambda: {"critical": 7, "high": 30},
                            load_runtime_queue=lambda *_, **__: (findings, None, set(findings), {high: "high", critical: "critical", kev: "high"})), \
                patch.object(triage, "open_issue") as opened, patch.object(triage, "osv_severity") as osv:
            self.assertEqual(triage.main(), 0)
            self.assertEqual([call.args[0] for call in opened.call_args_list], [kev, critical, high])
            osv.assert_not_called()


if __name__ == "__main__":
    unittest.main()
