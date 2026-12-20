#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Regression fixtures for the public lifecycle store and restricted runtime data."""
import importlib.util
import os
import unittest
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
        with patch.multiple(triage, TOKEN="test", triage_queue=lambda: ({}, True), open_triage_issues=lambda: {ticket: issue},
                            kev_catalog=lambda: {"CVE-2000-0002": "2026-01-01"}, sla_days=lambda: {"critical": 7, "high": 30},
                            load_runtime_queue=lambda *_, **__: ({}, None, set())), patch.object(triage, "gh") as gh:
            self.assertEqual(triage.main(), 1)
            gh.assert_not_called()


if __name__ == "__main__":
    unittest.main()
