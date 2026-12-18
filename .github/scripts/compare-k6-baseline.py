#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Compare a fresh k6 summary export against the committed read-baseline.

The committed baseline (perf/baselines/k6-read-baseline.json) currently carries
only the p(95) thresholds DECLARED in the k6 scripts — there is no measured
history yet (issue #3348). Until measured_p95_ms entries land via a reviewed PR,
this script compares a fresh run against the declared intent and reports the
diff range; it never invents a measured baseline.

Usage:
  compare-k6-baseline.py --summary run-summary.json \
      --definition openbank-ledger-service/src/test/k6/ledger-read-baseline.js \
      [--regression-percent 10] [--fail-on-breach]

Exit status: 0 = within range (or no comparable metrics), 1 = breach/regression
with --fail-on-breach, 2 = usage/contract error.
"""
import argparse
import json
import math
import sys
from pathlib import Path

BASELINE = Path(__file__).resolve().parent.parent.parent / "perf" / "baselines" / "k6-read-baseline.json"


def fail(message):
    print(f"::error::{message}")
    return 2


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--summary", required=True, help="k6 --summary-export JSON from the fresh run")
    parser.add_argument("--definition", required=True, help="k6 script path the run executed (baseline key)")
    parser.add_argument("--baseline", default=str(BASELINE), help="committed baseline JSON")
    parser.add_argument("--regression-percent", type=float, default=10.0,
                        help="allowed %% over the reference value before a regression is reported")
    parser.add_argument("--fail-on-breach", action="store_true",
                        help="exit 1 when any metric exceeds its reference range")
    args = parser.parse_args()

    try:
        baseline = json.loads(Path(args.baseline).read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return fail(f"cannot read committed baseline {args.baseline}: {exc}")
    try:
        summary = json.loads(Path(args.summary).read_text(encoding="utf-8"))
        metrics = summary["metrics"]
    except (OSError, ValueError, KeyError, TypeError) as exc:
        return fail(f"cannot read k6 summary export {args.summary}: {exc}")

    entry = baseline["scenarios"].get(args.definition)
    if entry is None:
        return fail(f"no baseline entry for definition {args.definition}; add it to {args.baseline} first")
    declared = entry["declared_intent_p95_ms"]
    measured_history = entry.get("measured_p95_ms") or {}

    invalid_references = []
    for name in declared:
        reference = measured_history.get(name)
        if reference is not None and (
            isinstance(reference, bool)
            or not isinstance(reference, (int, float))
            or not math.isfinite(reference)
            or reference < 0
        ):
            invalid_references.append(name)
    if invalid_references:
        return fail(f"invalid measured p(95) reference for declared metric(s): {', '.join(invalid_references)}")

    rows = []
    invalid = []
    for name, threshold in declared.items():
        metric = metrics.get(name) or {}
        # The CLI summary export uses flat metrics; handleSummary uses a values object.
        values = metric.get("values", metric) if isinstance(metric, dict) else {}
        p95 = values.get("p(95)") if isinstance(values, dict) else None
        if isinstance(p95, bool) or not isinstance(p95, (int, float)) or not math.isfinite(p95) or p95 < 0:
            invalid.append(name)
            rows.append((name, threshold, None, None, None, "not-measured"))
            continue
        reference = measured_history.get(name)
        reference_kind = "measured-history"
        if reference is None:
            reference = threshold
            reference_kind = "declared-intent"
        delta = p95 - reference
        percent = (delta / reference * 100.0) if reference else (0.0 if p95 == 0 else float("inf"))
        if reference_kind == "measured-history":
            status = "ok" if percent <= args.regression_percent else "regression"
        else:
            status = "ok" if p95 < threshold else "threshold-breach"
        rows.append((name, reference, p95, delta, percent, f"{status} (vs {reference_kind})"))

    if not rows:
        return fail(f"baseline entry {args.definition} declares no p95 thresholds")
    if invalid and args.fail_on_breach:
        return fail(f"missing or invalid numeric p(95) for declared metric(s): {', '.join(invalid)}")

    print(f"definition: {args.definition}")
    print(f"baseline:   {args.baseline} (status={baseline.get('status')})")
    header = f"{'metric':<40} {'ref_ms':>10} {'p95_ms':>10} {'delta_ms':>10} {'delta_%':>8}  verdict"
    print(header)
    print("-" * len(header))
    breached = 0
    for name, reference, p95, delta, percent, verdict in rows:
        ref_s = "-" if reference is None else f"{reference:.1f}"
        p95_s = "-" if p95 is None else f"{p95:.1f}"
        delta_s = "-" if delta is None else f"{delta:+.1f}"
        pct_s = "-" if percent is None else f"{percent:+.1f}"
        print(f"{name:<40} {ref_s:>10} {p95_s:>10} {delta_s:>10} {pct_s:>8}  {verdict}")
        if "breach" in verdict or "regression" in verdict:
            breached += 1

    unmeasured = sum(1 for r in rows if r[5] == "not-measured")
    print(f"\n{len(rows)} metric(s), {breached} over range, {unmeasured} not measured in this run.")
    if breached:
        if any("threshold-breach" in r[5] for r in rows):
            print("::warning::no measured history exists yet; breaches are against declared intent only.")
        if any("regression" in r[5] for r in rows):
            print("::warning::measured p95 regression exceeds the allowed regression tolerance.")
        if args.fail_on_breach:
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
