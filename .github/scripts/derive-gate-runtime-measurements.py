#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Snapshot measured per-gate wall time from CI's own ADR-0255 `--json` artifacts.

`check-gate-observability-declarations.py` rejects a `budget_seconds` below the measured p95
runtime of its gate (times a headroom factor). This writes the measurement it compares against:
`.github/gates/gate-runtime-measurements.json`.

WHY A COMMITTED SNAPSHOT, NOT A LIVE QUERY
    The ci_gate_runs warehouse has no public ingress (see derive-gate-observability-budgets.py),
    and a gate that downloads artifacts at run time fails open the day the API is rate limited.
    The source used here is the `gate-results-*` artifact `ci.yml` uploads on every run: the same
    record run-gates.py wrote, on the runner class that enforces the budget. The OUTPUT is
    committed with its exact query in `_provenance`, so the number can be re-derived.

POPULATION
    Completed `ci.yml` runs on `main` triggered by `push` (one per merge, every shard runs and no
    self-test is skipped by PR scoping), newest first, `--runs` of them. A gate's sample is its
    `seconds` field (wall, self-test included) minus the wall of a TRACED self-test: main traces
    every self-test under strace and run-gates.py keeps that cost out of the budget comparison.
    A TIMEOUT record is kept at its wall (the timeout): dropping it would remove exactly the
    slowest samples. `setup` / `not_evaluated` / `unfalsified` records are dropped -- the gate
    did not do its work.

USAGE
    derive-gate-runtime-measurements.py --runs 30          # rewrite the snapshot (needs gh)
    derive-gate-runtime-measurements.py --self-test        # offline
"""
from __future__ import annotations

import argparse
import datetime
import json
import math
import pathlib
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / ".github" / "gates" / "gate-runtime-measurements.json"
REPO = "JiRaska/open-bank-oss"
MIN_RUNS = 10


def p95(values):
    s = sorted(values)
    return s[max(0, math.ceil(len(s) * 0.95) - 1)]


def is_sample(rec):
    """False for a record that timed something other than the gate's own work.

    `unfalsified`: the self-test failed or was killed, so `run:` never executed. Such a record also
    carries no trace marker, so its traced wall could not be subtracted below."""
    return (rec.get("seconds") is not None and rec.get("status") != "unfalsified"
            and rec.get("failure_kind") not in ("setup", "not_evaluated", "unfalsified"))


def budgeted_seconds(rec):
    """The wall time run-gates.py compares with `budget_seconds`: a TRACED self-test is excluded.

    Every push run traces the self-tests under strace, which multiplies their wall time (a 4 s gate
    reads as 58 s). run-gates.py already subtracts that cost, so a snapshot that kept it would demand
    budgets far above anything the runner enforces, and the budget would stop noticing a real
    regression. `selftest_undeclared_reads` is null when this run did not trace; a traced self-test that failed is dropped by is_sample()."""
    seconds = float(rec["seconds"])
    if rec.get("selftest_undeclared_reads") is None:
        return seconds
    return max(0.0, seconds - float(rec.get("selftest_seconds") or 0))


def self_test():
    cases = [
        ("traced self-test is excluded", {"seconds": 58.0, "selftest_seconds": 54.0,
                                          "selftest_undeclared_reads": []}, 4.0),
        ("untraced self-test counts", {"seconds": 6.0, "selftest_seconds": 2.0,
                                       "selftest_undeclared_reads": None}, 6.0),
        ("a gate without a self-test counts whole", {"seconds": 26.0}, 26.0),
    ]
    bad = [f"{name}: got {budgeted_seconds(rec)}, want {want}" for name, rec, want in cases
           if abs(budgeted_seconds(rec) - want) > 1e-9]
    samples = [
        ("a passing record is a sample", {"seconds": 1.0, "status": "ok"}, True),
        ("a timed-out run is a sample", {"seconds": 420.0, "status": "failed", "failure_kind": "timeout"}, True),
        ("a failed traced self-test is dropped", {"seconds": 58.0, "status": "unfalsified",
                                                 "selftest_seconds": 54.0}, False),
        ("an unfalsified advisory gate is dropped", {"seconds": 58.0, "status": "warned",
                                                    "failure_kind": "unfalsified"}, False),
        ("a gate that could not read its subject is dropped", {"seconds": 3.0, "status": "failed",
                                                              "failure_kind": "not_evaluated"}, False),
    ]
    bad += [f"{name}: is_sample != {want}" for name, rec, want in samples if is_sample(rec) != want]
    for line in bad:
        print(f"SELF-TEST FAIL: {line}")
    if not bad:
        print(f"self-test OK ({len(cases) + len(samples)} cases)")
    return 1 if bad else 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--runs", type=int, default=30, choices=range(MIN_RUNS, 101),
                    metavar=f"{{{MIN_RUNS}..100}}")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    query = (f"repos/{REPO}/actions/workflows/ci.yml/runs?branch=main&event=push"
             f"&status=completed&per_page={args.runs}")
    runs = json.loads(subprocess.run(["gh", "api", query], check=True, capture_output=True,
                                     text=True).stdout)["workflow_runs"][: args.runs]
    samples, used = {}, []
    for run in runs:
        with tempfile.TemporaryDirectory() as d:
            p = subprocess.run(["gh", "run", "download", str(run["id"]), "-R", REPO,
                                "-p", "gate-results-*", "-D", d], capture_output=True, text=True)
            files = sorted(pathlib.Path(d).glob("*/*.json"))
            if p.returncode != 0 or not files:
                sys.stderr.write(f"skip run {run['id']}: no gate-results artifact\n")
                continue
            used.append(run["id"])
            for f in files:
                for rec in json.loads(f.read_text()):
                    if not is_sample(rec):
                        continue
                    samples.setdefault(rec["id"], []).append(budgeted_seconds(rec))
    if len(used) < MIN_RUNS:
        sys.exit(f"::error::only {len(used)} runs yielded gate-results artifacts (< {MIN_RUNS}); "
                 "refusing to write a snapshot from too few samples")
    gates = {g: {"n": len(v), "p95_seconds": round(p95(v), 2), "max_seconds": round(max(v), 2)}
             for g, v in sorted(samples.items())}
    doc = {
        "_comment": "DERIVED, not hand-written. Regenerate with "
                    ".github/scripts/derive-gate-runtime-measurements.py.",
        "_provenance": {
            "source": "ci.yml gate-results-* artifacts (ADR-0255 --json), `seconds` minus a traced `selftest_seconds`",
            "query": f"gh api '{query}'",
            "runs_used": len(used),
            "newest_run": used[0],
            "oldest_run": used[-1],
            "derived_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        },
        "gates": gates,
    }
    OUT.write_text(json.dumps(doc, indent=2) + "\n")
    print(f"wrote {OUT.relative_to(ROOT)}: {len(gates)} gates from {len(used)} runs")


if __name__ == "__main__":
    sys.exit(main())
