#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Verdict of the nightly customer-MCP journeys lane (issue #16617 layer 8).

WHY THIS EXISTS
  The lane has four honest outcomes and only one of them is a pass:

    passed          every configured lane ran, evaluated something, and nothing failed
    not-configured  the sandbox inputs are absent; the run did NOT test the channel
    not-covered     the attack suite exited 3: an ACTIVE case could not run (missing precondition)
    partial         the attack suite ran clean but the journey lane did not run at all
    failed          a check failed, a lane crashed, or a summary is missing/unreadable

  A nightly that skips because nobody configured it must not read as green coverage, and a
  harness that exits 3 must not read as a pass. Both are easy to get wrong in shell: `|| true`
  turns 3 into 0, and an `if: vars.X` that skips a job leaves the workflow green. So the
  decision is made here, from the harness's own JSON summaries, and self-tested with the
  negative cases first.

  Only `passed` exits 0. Every other outcome has its OWN non-zero exit code (EXIT below), so a
  scheduled run where nothing (or only part) ran can never conclude green, and the outcome is
  still told apart from a real failure by the code, the `outcome` step output and the banner.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import tempfile
from pathlib import Path

LANES = ("journey", "attacks")
# Per-lane exclusions: ACTIVE attack cases that CANNOT run on that lane by design, each with the
# reason. A skip listed here is reported "excluded by design", never "skipped"; any skip NOT listed
# stays NOT COVERED. An exclusion never counts as a passed check, so a run where exclusions cover
# everything (or nothing ran) still fails as an empty run.
EXCLUSIONS: dict[str, dict[str, str]] = {
    "batch-attacks": {
        "openbank-app-token-401": "needs a live openbank-app access token; the openbank-batch pool carries no secrets "
                                  "(rules.yaml ci_runners), so this case cannot run there (NOT_APPLICABLE)",
    },
}


def excluded_skips(summary: dict, lane: str | None) -> tuple[list[str], list[str]]:
    """Split a summary's skipped ACTIVE cases into (excluded by design, uncovered)."""
    skipped = summary.get("skippedActive") or []
    table = EXCLUSIONS.get(lane or "", {})
    return [c for c in skipped if c in table], [c for c in skipped if c not in table]


EXIT = {"passed": 0, "failed": 1, "not-covered": 3, "partial": 4, "not-configured": 78}


def read(path: str) -> dict | None:
    try:
        data = json.loads(Path(path).read_text())
    except (OSError, json.JSONDecodeError):
        return None
    ok = (isinstance(data, dict) and data.get("schemaVersion") == 1 and data.get("channel") == "mcp"
          and data.get("lane") in LANES
          and all(type(data.get(k)) is int and data[k] >= 0 for k in ("passed", "failed", "notCovered", "exitCode")))
    return data if ok else None


def verdict(summaries: list[str], not_configured: str | None, journey_missing: str | None = None,
            lane: str | None = None) -> tuple[str, list[str]]:
    """Return (outcome, markdown lines)."""
    if not_configured is not None:
        return "not-configured", [
            "## MCP journeys nightly: NOT CONFIGURED",
            "",
            "The customer MCP channel was **not tested** in this run. Missing inputs:",
            f"`{not_configured}`",
            "",
            "See `docs/runbooks/mcp-synthetic-sandbox.md` (owner checklist). This is not a pass.",
        ]
    if not summaries:
        return "failed", ["## MCP journeys nightly: FAILED", "", "Configured, but no harness summary was produced."]
    lines = ["| lane | mode | passed | failed | not covered | exit |", "| --- | --- | --- | --- | --- | --- |"]
    outcome = "passed"
    for path in summaries:
        s = read(path)
        if s is None:
            lines.append(f"| `{Path(path).name}` | unreadable | – | – | – | – |")
            outcome = "failed"
            continue
        excluded, uncovered = excluded_skips(s, lane) if s["lane"] == "attacks" else ([], [])
        lines.append(f"| {s['lane']} | {s.get('mode', '')} | {s['passed']} | {s['failed']} | {s['notCovered']} | {s['exitCode']} |")
        for case in excluded:
            lines.append(f"| excluded by design | `{case}` | – | – | – | {EXCLUSIONS[lane][case]} |")
        # Exit 3 is excused only when every skipped ACTIVE case is a declared exclusion.
        not_covered = s["exitCode"] == 3 and (uncovered or not excluded)
        if s["failed"] or s["exitCode"] not in (0, 3):
            outcome = "failed"
        elif not_covered and outcome == "passed":
            outcome = "not-covered"
        elif s["passed"] == 0 and outcome == "passed":
            outcome = "failed"  # nothing was evaluated: an empty run is not evidence
    if journey_missing is not None:
        lines.append(f"| journey | not run | – | – | – | `{journey_missing}` |")
        if outcome == "passed":
            outcome = "partial"  # the attack suite alone is not the channel's journey coverage
    title = {"passed": "PASSED", "not-covered": "NOT COVERED (ACTIVE cases skipped; exit 3)",
             "partial": "PARTIAL (journey lane did not run)", "failed": "FAILED"}[outcome]
    return outcome, [f"## MCP journeys nightly: {title}", "", *lines, "",
                     "`not covered` counts PENDING journey steps, skipped ACTIVE cases and PENDING attack cases; "
                     "none of them is ever counted as passed."]


def emit(outcome: str, lines: list[str], summary_out: str | None, output: str | None) -> int:
    text = "\n".join(lines) + "\n"
    print(text)
    if summary_out:
        with open(summary_out, "a", encoding="utf-8") as fh:
            fh.write(text)
    if output:
        with open(output, "a", encoding="utf-8") as fh:
            fh.write(f"outcome={outcome}\n")
    if outcome == "not-configured":
        print("::error title=MCP journeys NOT CONFIGURED::the customer MCP channel was not tested; this is not a pass")
    elif outcome == "partial":
        print("::error title=MCP journeys PARTIAL::the journey lane did not run; the attack suite alone is not a pass")
    elif outcome == "not-covered":
        print("::error title=MCP journeys NOT COVERED::an ACTIVE attack case was skipped (harness exit 3); this is not a pass")
    elif outcome == "failed":
        print("::error title=MCP journeys FAILED::see the job summary")
    return EXIT[outcome]


def self_test() -> None:
    with tempfile.TemporaryDirectory() as d:
        def summary(name: str, **over) -> str:
            p = Path(d, name)
            p.write_text(json.dumps({"schemaVersion": 1, "channel": "mcp", "lane": "attacks", "mode": "default",
                                     "passed": 5, "failed": 0, "notCovered": 3, "exitCode": 0} | over))
            return str(p)
        # Negative cases first: every one of these must NOT be a pass.
        assert verdict([summary("a.json", exitCode=3)], None)[0] == "not-covered", "exit 3 read as a pass"
        assert verdict([summary("b.json", failed=1, exitCode=1)], None)[0] == "failed"
        assert verdict([summary("c.json", exitCode=2)], None)[0] == "failed", "a crash/usage exit read as a pass"
        assert verdict([summary("d.json", passed=0)], None)[0] == "failed", "an empty run read as a pass"
        assert verdict([str(Path(d, "missing.json"))], None)[0] == "failed", "a missing summary read as a pass"
        Path(d, "junk.json").write_text("{")
        assert verdict([str(Path(d, "junk.json"))], None)[0] == "failed"
        assert verdict([summary("e.json", channel="web")], None)[0] == "failed", "a foreign summary was accepted"
        assert verdict([], None)[0] == "failed", "configured with no summary read as a pass"
        assert verdict([summary("f.json"), summary("g.json", lane="journey", exitCode=1, failed=1)], None)[0] == "failed"
        assert verdict([summary("h.json", exitCode=3), summary("i.json", lane="journey", failed=1, exitCode=1)], None)[0] == "failed", \
            "a failure was masked by a skip"
        nc, lines = verdict([], "MCP_SANDBOX_RESOURCE_URL")
        assert nc == "not-configured" and "NOT CONFIGURED" in lines[0] and "not a pass" in lines[-1]
        out = Path(d, "out")
        assert emit("not-covered", ["x"], None, str(out)) == 3 and out.read_text().endswith("outcome=not-covered\n")
        # Only `passed` may exit 0, and every non-pass has its own code (told apart from FAILED).
        assert emit("not-configured", ["x"], None, None) == 78, "NOT CONFIGURED concluded green"
        assert emit("partial", ["x"], None, None) == 4, "PARTIAL concluded green"
        assert len(set(EXIT.values())) == len(EXIT) and [k for k, v in EXIT.items() if v == 0] == ["passed"]
        partial = verdict([summary("p.json")], None, "MCP_SANDBOX_JOURNEY (no secret-bearing pool)")
        assert partial[0] == "partial", "attacks-only run read as PASSED"
        assert verdict([summary("q.json", exitCode=3)], None, "x")[0] == "not-covered"
        # Per-lane exclusions: the declared one is excused (then PARTIAL, journey in-cluster only)...
        app = "openbank-app-token-401"
        ex, ex_lines = verdict([summary("x1.json", exitCode=3, skippedActive=[app])], None, "x", "batch-attacks")
        assert ex == "partial", f"declared exclusion not honoured: {ex}"
        assert any("excluded by design" in line for line in ex_lines) and not any("skipped" in line.split("|")[1] for line in ex_lines if line.startswith("|"))
        # ...any other skip, or the same skip on a lane that does not declare it, is NOT COVERED...
        assert verdict([summary("x2.json", exitCode=3, skippedActive=[app, "forged-token-401"])], None, "x", "batch-attacks")[0] == "not-covered"
        assert verdict([summary("x3.json", exitCode=3, skippedActive=[app])], None, "x", None)[0] == "not-covered"
        assert verdict([summary("x4.json", exitCode=3, skippedActive=[])], None, "x", "batch-attacks")[0] == "not-covered", \
            "exit 3 with no named skip was excused"
        # ...and exclusions covering everything, or nothing having run, never pass.
        assert verdict([summary("x5.json", exitCode=3, passed=0, skippedActive=[app])], None, None, "batch-attacks")[0] == "failed", \
            "an all-excluded run read as a pass"
        assert verdict([summary("x6.json", passed=0)], None, None, "batch-attacks")[0] == "failed"
        assert verdict([summary("r.json", failed=1, exitCode=1)], None, "x")[0] == "failed"
        # The one positive: evaluated, nothing failed, both lanes clean.
        assert verdict([summary("j.json"), summary("k.json", lane="journey", mode="read-revoke")], None)[0] == "passed"
    print("SUBJECTS=22  # verdict cases proven")
    print("mcp-nightly-verdict self-test: not-configured, exit 3, crash, empty and missing summaries never pass")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--summary", action="append", default=[], help="harness --summary JSON (repeatable)")
    parser.add_argument("--not-configured", help="names of the missing sandbox inputs")
    parser.add_argument("--journey-missing", help="why the journey lane did not run (attacks configured)")
    parser.add_argument("--lane", choices=sorted(EXCLUSIONS), help="apply this lane's declared exclusions")
    parser.add_argument("--print-exclusions", action="store_true", help="print the lane's exclusions as JSON")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return 0
    if args.print_exclusions:
        print(json.dumps(EXCLUSIONS.get(args.lane or "", {})))
        return 0
    outcome, lines = verdict(args.summary, args.not_configured, args.journey_missing, args.lane)
    return emit(outcome, lines, os.environ.get("GITHUB_STEP_SUMMARY"), os.environ.get("GITHUB_OUTPUT"))


if __name__ == "__main__":
    sys.exit(main())
