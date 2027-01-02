#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Run the PromQL unit tests against the real PrometheusRule manifests.
#
# promtool consumes bare `groups:` documents; the repo ships Prometheus Operator
# PrometheusRule CRs. This unwraps `.spec` from each named CR into a temp dir and points
# promtool at that, so the tests run against the SHIPPED expression -- not a copy of it that
# can drift. Every rule file named by a test's `rule_files:` must exist as a CR here.
#
# Usage: openbank-infra/tests/promtool/run.sh [test-file ...]
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
RULES_DIR="$REPO/openbank-infra/gitops/components/observability"
PAYMENTS_DIR="$REPO/openbank-infra/gitops/components/payments"
BILLING_RULES="$REPO/openbank-infra/gitops/components/billing/prometheus-rules-billing.yaml"
LENDING_RULES="$REPO/openbank-infra/gitops/components/lending/prometheus-rules.yaml"
PARTY_RULES="$REPO/openbank-infra/gitops/components/party/prometheus-rules-clamav.yaml"

command -v promtool >/dev/null || { echo "promtool not on PATH"; exit 127; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

python3 - "$RULES_DIR" "$PAYMENTS_DIR" "$BILLING_RULES" "$LENDING_RULES" "$PARTY_RULES" "$WORK" <<'PY'
import sys, pathlib, yaml
src, payments, billing, lending, party, dst = map(pathlib.Path, sys.argv[1:])
for f in sorted(src.glob("prometheus-rules-*.yaml")):
    for doc in yaml.safe_load_all(f.read_text()):
        if isinstance(doc, dict) and doc.get("kind") == "PrometheusRule":
            (dst / f.name).write_text(yaml.safe_dump(doc["spec"], sort_keys=False))
# Every payments rule file (prometheus-rules.yaml plus the per-concern prometheus-rules-*.yaml,
# e.g. the #13623 unsettled-booking rules), one unwrapped file per CR named payments-<name>.yaml.
# A glob, not a list: a new payments rule file is testable the moment it exists.
payment_files = sorted(payments.glob("prometheus-rules*.yaml"))
if not payment_files:
    sys.exit(f"no PrometheusRule files under {payments}")
for f in payment_files:
    for doc in yaml.safe_load_all(f.read_text()):
        if isinstance(doc, dict) and doc.get("kind") == "PrometheusRule":
            name = doc["metadata"]["name"]
            out = dst / f"payments-{name}.yaml"
            if out.exists():
                sys.exit(f"duplicate PrometheusRule name {name} in {payments}")
            out.write_text(yaml.safe_dump(doc["spec"], sort_keys=False))
for doc in yaml.safe_load_all(billing.read_text()):
    if isinstance(doc, dict) and doc.get("kind") == "PrometheusRule":
        (dst / billing.name).write_text(yaml.safe_dump(doc["spec"], sort_keys=False))
# Lending ships one CR; unwrapped as lending-<file name> so it cannot collide with a same-named file.
for doc in yaml.safe_load_all(lending.read_text()):
    if isinstance(doc, dict) and doc.get("kind") == "PrometheusRule":
        (dst / f"lending-{lending.name}").write_text(yaml.safe_dump(doc["spec"], sort_keys=False))
for doc in yaml.safe_load_all(party.read_text()):
    if isinstance(doc, dict) and doc.get("kind") == "PrometheusRule":
        (dst / f"party-{party.name}").write_text(yaml.safe_dump(doc["spec"], sort_keys=False))
PY

# Enumerated label values: a matcher on a value the exporter never emits is a rule that can
# never fire, and a fixture copied from the rule agrees with it (RolloutAnalysisAborted matched
# "Aborted" twice over, #4584 and #15101). Values read live with
# `label/phase/values?match[]=rollout_phase` (Argo Rollouts v1.10). Fails on any other value.
python3 - "$WORK" <<'PY'
import pathlib, re, sys
work = pathlib.Path(sys.argv[1])
KNOWN = {"rollout_phase": ("phase", {"Progressing", "Paused", "Completed", "Error", "Abort", "Timeout"})}
bad, files = [], sorted(work.glob("*.yaml"))
for f in files:
    text = f.read_text()
    for metric, (label, allowed) in KNOWN.items():
        for m in re.finditer(metric + r"\{([^}]*)\}", text):
            for v in re.findall(label + r'\s*=~?\s*"([^"]*)"', m.group(1)):
                for alt in v.split("|"):
                    if alt not in allowed:
                        bad.append(f"{f.name}: {metric}{{{label}=\"{alt}\"}}; the exporter emits only {sorted(allowed)}")
if bad:
    sys.exit("rule matches a label value that is never emitted:\n  " + "\n  ".join(bad))
print(f"label-value check: {len(files)} rule files, known metrics {sorted(KNOWN)}")
PY

# Sanity: promtool must accept every unwrapped file before any test runs. A test that
# "passes" against a rule file promtool could not parse would be testing nothing.
promtool check rules "$WORK"/*.yaml >/dev/null

tests=("$@")
if [ ${#tests[@]} -eq 0 ]; then
  # shellcheck disable=SC2207
  tests=($(find "$HERE" -name '*_test.yaml' | sort))
fi

# The test files are independent, and run one after another they are most of this gate's wall
# time. Run a bounded number at once. Each file records its own exit code; a file with no
# recorded 0 fails the run, so a worker that dies or is never started cannot read as a pass.
jobs="${PROMTOOL_JOBS:-4}"
case "$jobs" in ''|*[!0-9]*) jobs_ok=0 ;; *) jobs_ok=$((10#$jobs > 0)) ;; esac
[ "$jobs_ok" = 1 ] || { echo "PROMTOOL_JOBS must be a positive integer, got '$jobs'"; exit 2; }

# rule_files: are written relative to the test file; run from the unwrapped dir so the
# bare filenames resolve there. Copy and result are keyed by position: every file is copied
# before any runs, so two files with the same name must not overwrite each other.
i=0
for t in "${tests[@]}"; do
  mkdir "$WORK/result-$i"
  copy="$i-$(basename "$t")"
  cp "$t" "$WORK/$copy"
  printf '%s\0%s\0' "$i" "$copy"
  i=$((i + 1))
done >"$WORK/queue"

# The worker always exits 0: xargs stops scheduling on 255, and the verdict is read below.
( cd "$WORK" && xargs -0 -n 2 -P "$jobs" bash -c '
  promtool test rules "$2" >"result-$1/out" 2>&1
  echo "$?" >"result-$1/rc"
' worker <queue ) || true

status=0
i=0
for t in "${tests[@]}"; do
  cat "$WORK/result-$i/out" 2>/dev/null || true
  if [ "$(cat "$WORK/result-$i/rc" 2>/dev/null)" != "0" ]; then
    echo "FAILED: $t"
    status=1
  fi
  i=$((i + 1))
done
echo "promtool unit tests: ${#tests[@]} files, $jobs at a time"
exit $status
