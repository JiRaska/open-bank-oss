#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Contract test for compare-k6-baseline.py (no k6 runtime required)."""
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(os.environ.get(
    "COMPARE_K6_BASELINE_SCRIPT",
    Path(__file__).resolve().parent / "compare-k6-baseline.py",
))
DEFINITION = "svc/src/test/k6/svc-read-baseline.js"


def run(script_args):
    return subprocess.run([sys.executable, str(SCRIPT), *script_args],
                          capture_output=True, text=True)


def write(directory, name, document):
    path = Path(directory) / name
    path.write_text(json.dumps(document), encoding="utf-8")
    return str(path)


def baseline_doc(measured=None):
    return {
        "baseline_version": 1,
        "status": "no-measured-history-yet" if measured is None else "measured-history",
        "scenarios": {
            DEFINITION: {
                "declared_intent_p95_ms": {"svc_list_ms": 800.0, "svc_detail_ms": 300.0},
                "measured_p95_ms": measured,
            },
        },
    }


def summary_doc(p95_list, p95_detail):
    return {"metrics": {
        "svc_list_ms": {"values": {"p(95)": p95_list}},
        "svc_detail_ms": {"values": {"p(95)": p95_detail}},
    }}


def main():
    failures = []
    with tempfile.TemporaryDirectory() as tmp:
        baseline = write(tmp, "baseline.json", baseline_doc())
        measured_baseline = write(tmp, "measured-baseline.json", baseline_doc({
            "svc_list_ms": 800.0,
            "svc_detail_ms": 300.0,
        }))

        def case(name, summary, expected_code, must_contain=(), must_not_contain=(),
                 baseline_path=baseline, extra_args=(), fail_on_breach=True):
            summary_path = write(tmp, "summary.json", summary)
            args = ["--summary", summary_path, "--definition", DEFINITION,
                    "--baseline", baseline_path, *extra_args]
            if fail_on_breach:
                args.append("--fail-on-breach")
            result = run(args)
            if result.returncode != expected_code:
                failures.append(f"{name}: exit {result.returncode}, want {expected_code}; "
                                f"stdout={result.stdout!r}; stderr={result.stderr!r}")
            for needle in must_contain:
                if needle not in result.stdout:
                    failures.append(f"{name}: stdout missing {needle!r}")
            for needle in must_not_contain:
                if needle in result.stdout:
                    failures.append(f"{name}: stdout unexpectedly contains {needle!r}")

        case("within declared intent", summary_doc(700.0, 299.0), 0,
             ["ok (vs declared-intent)"])
        case("threshold breach fails", summary_doc(900.0, 299.0), 1,
             ["threshold-breach (vs declared-intent)", "no measured history exists yet"])
        case("declared intent rejects equality", summary_doc(800.0, 299.0), 1,
             ["threshold-breach (vs declared-intent)"])
        case("declared intent rejects just above threshold", summary_doc(800.01, 299.0), 1,
             ["threshold-breach (vs declared-intent)"])
        case("measured history allows exact regression tolerance",
             summary_doc(880.0, 300.0), 0, ["ok (vs measured-history)"],
             baseline_path=measured_baseline, extra_args=["--regression-percent", "10"])
        case("measured history rejects just above regression tolerance",
             summary_doc(880.01, 300.0), 1, ["regression (vs measured-history)"],
             must_not_contain=["no measured history exists yet"],
             baseline_path=measured_baseline, extra_args=["--regression-percent", "10"])
        case("zero p95 is valid against positive measured history",
             summary_doc(0.0, 300.0), 0, ["ok (vs measured-history)"],
             baseline_path=measured_baseline, extra_args=["--regression-percent", "10"])

        zero_baseline = write(tmp, "zero-baseline.json", baseline_doc({
            "svc_list_ms": 0.0,
            "svc_detail_ms": 300.0,
        }))
        case("zero measured reference rejects positive p95",
             summary_doc(100000.0, 300.0), 1, ["regression (vs measured-history)"],
             baseline_path=zero_baseline, extra_args=["--regression-percent", "10"])
        case("zero measured reference allows zero p95",
             summary_doc(0.0, 300.0), 0, ["ok (vs measured-history)"],
             baseline_path=zero_baseline, extra_args=["--regression-percent", "10"])
        for label, invalid in (
            ("negative", -1.0),
            ("true boolean", True),
            ("false boolean", False),
            ("string", "800"),
            ("NaN", float("nan")),
            ("infinity", float("inf")),
        ):
            invalid_baseline = write(tmp, f"invalid-{label.replace(' ', '-')}.json", baseline_doc({
                "svc_list_ms": invalid,
                "svc_detail_ms": 300.0,
            }))
            case(f"invalid measured reference {label} fails closed",
                 summary_doc(0.0, 300.0), 2, ["::error::", "svc_list_ms"],
                 baseline_path=invalid_baseline, extra_args=["--regression-percent", "10"])

        case("empty export fails closed", {"metrics": {}}, 2,
             ["::error::", "svc_list_ms", "svc_detail_ms"])
        case("partially missing export fails closed",
             {"metrics": {"svc_list_ms": {"values": {"p(95)": 700.0}}}}, 2,
             ["::error::", "svc_detail_ms"])
        case("missing p95 key fails closed",
             {"metrics": {"svc_list_ms": {"values": {"p(95):": 1}}}}, 2,
             ["::error::", "svc_list_ms", "svc_detail_ms"])
        for label, invalid in (
            ("null", None),
            ("string", "700"),
            ("boolean", True),
            ("negative", -1.0),
            ("NaN", float("nan")),
            ("infinity", float("inf")),
        ):
            case(f"invalid p95 {label} fails closed", summary_doc(700.0, invalid), 2,
                 ["::error::", "svc_detail_ms"])

        case("report-only mode still reports missing metrics", {"metrics": {}}, 0,
             ["not-measured"], fail_on_breach=False)

        unknown = run(["--summary", write(tmp, "s.json", summary_doc(1.0, 1.0)),
                       "--definition", "nope.js", "--baseline", baseline])
        if unknown.returncode != 2:
            failures.append(f"unknown definition: exit {unknown.returncode}, want 2")

    if failures:
        for failure in failures:
            print(f"FAIL: {failure}")
        return 1
    print("compare-k6-baseline: all contract cases pass")
    return 0


if __name__ == "__main__":
    sys.exit(main())
