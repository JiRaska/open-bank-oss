#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Contract test for compare-k6-baseline.py (no k6 runtime required)."""
import json
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "compare-k6-baseline.py"


def run(script_args):
    return subprocess.run([sys.executable, str(SCRIPT), *script_args],
                          capture_output=True, text=True)


def write(directory, name, document):
    path = Path(directory) / name
    path.write_text(json.dumps(document), encoding="utf-8")
    return str(path)


def baseline_doc():
    return {
        "baseline_version": 1,
        "status": "no-measured-history-yet",
        "scenarios": {
            "svc/src/test/k6/svc-read-baseline.js": {
                "declared_intent_p95_ms": {"svc_list_ms": 800.0, "svc_detail_ms": 300.0},
                "measured_p95_ms": None,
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

        def case(name, summary, expected_code, must_contain):
            summary_path = write(tmp, "summary.json", summary)
            result = run(["--summary", summary_path, "--definition",
                          "svc/src/test/k6/svc-read-baseline.js",
                          "--baseline", baseline, "--fail-on-breach"])
            if result.returncode != expected_code:
                failures.append(f"{name}: exit {result.returncode}, want {expected_code}")
            for needle in must_contain:
                if needle not in result.stdout:
                    failures.append(f"{name}: stdout missing {needle!r}")

        case("within declared intent", summary_doc(700.0, 300.0), 0, ["ok (vs declared-intent)"])
        case("threshold breach fails", summary_doc(900.0, 300.0), 1,
             ["threshold-breach (vs declared-intent)", "svc_list_ms"])
        case("missing metric reported", {"metrics": {"svc_list_ms": {"values": {"p(95):": 1}}}}, 0,
             ["not-measured"])
        case("not-measured metric", {"metrics": {"svc_list_ms": {"values": {"p(95)": 700.0}}}}, 0,
             ["not-measured"])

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
