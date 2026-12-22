#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Publish aggregate offline evidence from the two deterministic evaluation workflows."""

import argparse
from datetime import datetime
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import re

SUITES = {"copilot-proposal-quality", "fraud-review-queue"}
VERSION = re.compile(r"[A-Za-z0-9._-]{1,40}")


def evidence(report):
    suite = report["suite"]
    if suite not in SUITES:
        raise ValueError("Unknown evaluation suite")
    version = report["version"]
    rule_version = report["ruleVersion"] if suite == "fraud-review-queue" else "not-applicable"
    if not VERSION.fullmatch(version) or not VERSION.fullmatch(rule_version):
        raise ValueError("Invalid benchmark version")
    total = report["total"]
    passed = report["passed"]
    unavailable = report["unavailable"] if suite == "copilot-proposal-quality" else 0
    if any(type(n) is not int or n < 0 for n in (total, passed, unavailable)):
        raise ValueError("Invalid scenario counts")
    scored = total - unavailable
    if passed > scored:
        raise ValueError("Inconsistent scenario counts")
    run_at = datetime.fromisoformat(report["runAt"])
    if run_at.utcoffset() is None:
        raise ValueError("Report time requires timezone")
    return {
        "schemaVersion": 1,
        "kind": "offline-deterministic-benchmark",
        "suite": suite,
        "suiteVersion": version,
        "ruleVersion": rule_version,
        "reportTimestamp": int(run_at.timestamp()),
        "eligible": total,
        "scored": scored,
        "passed": passed,
        "unavailable": unavailable,
    }


def attributes(**values):
    return [{"key": key, "value": {"stringValue": value}} for key, value in values.items()]


def payload(record):
    points = []
    for measure in ("eligible", "scored", "passed", "unavailable", "reportTimestamp"):
        points.append({
            "attributes": attributes(
                suite=record["suite"], suite_version=record["suiteVersion"], rule_version=record["ruleVersion"],
                metric=measure,
            ),
            "timeUnixNano": str(record["reportTimestamp"] * 1_000_000_000),
            "asInt": str(record[measure]),
        })
    return {
        "resourceMetrics": [{
            "resource": {"attributes": attributes(**{"service.name": "openbank-app-ci"})},
            "scopeMetrics": [{"metrics": [{"name": "ci.ai.eval.evidence", "gauge": {"dataPoints": points}}]}],
        }],
    }


def publish(token, record):
    connection = HTTPSConnection("ci-metrics.open-bank.tech", timeout=15)
    try:
        connection.request(
            "POST",
            "/v1/metrics",
            body=json.dumps(payload(record)).encode(),
            headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
        )
        result = connection.getresponse()
        if result.status != 200:
            raise ValueError(f"CI metrics gateway returned HTTP {result.status}")
        response = json.loads(result.read() or "{}")
        if response.get("partialSuccess"):
            raise ValueError("CI metrics gateway reported partial success")
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--publish", action="store_true")
    args = parser.parse_args()
    record = evidence(json.loads(args.report.read_text()))
    print(json.dumps(record))
    if args.publish:
        token = os.environ.get("AI_EVAL_METRICS_TOKEN")
        if not token:
            print("::notice::AI_EVAL_METRICS_TOKEN is unset; retained benchmark evidence is available as an artifact.")
            return
        publish(token, record)


if __name__ == "__main__":
    main()
