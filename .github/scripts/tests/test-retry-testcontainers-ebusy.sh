#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
runner="${here}/retry-testcontainers-ebusy.sh"
workflows="${here}/../workflows"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

cat >"$tmp/fake-build" <<'SH'
#!/usr/bin/env bash
count=0
[ ! -f "$COUNT_FILE" ] || count="$(cat "$COUNT_FILE")"
count=$((count + 1))
printf '%s\n' "$count" >"$COUNT_FILE"
results="$SERVICE/build/test-results/test"
rm -rf "$results"; mkdir -p "$results"
suite() {
  printf '<testsuite><testcase classname="%s" name="t"><failure>%s</failure></testcase></testsuite>' "$1" "$2" >"$results/TEST-$1.xml"
}
start_failure='IllegalStateException: Wait strategy failed. Container exited with code 126'
[ "${DURATION:-0}" = 0 ] || sleep "$DURATION"
case "$MODE" in
  normal) echo 'AssertionError: expected 1, got 2'; suite A 'AssertionError'; exit 1 ;;
  prose)
    echo 'Test name mentions sh: /tmp/testcontainers_start.sh: Text file busy but this failed elsewhere'
    exit 1 ;;
esac
[ "$count" -eq 1 ] || [ "$MODE" = persistent ] || exit 0
echo 'Container exited with code 126'
echo 'Log output from the failed container:'
echo '2026-09-30T17:57:56Z sh: /tmp/testcontainers_start.sh: Text file busy'
[ "$MODE" = persistent ] ||
  printf '\tat io.quarkus.kafka.client.deployment.DevServicesKafkaProcessor.startKafkaDevService(DevServicesKafkaProcessor.java:1)\n'
task=":$SERVICE:test"
case "$MODE" in
  mixed) suite IT "$start_failure"; suite Other 'AssertionError: expected 1, got 2' ;;
  other-task) suite IT "$start_failure"; echo "Execution failed for task ':$SERVICE:koverVerify'." ;;
  no-evidence) ;;
  no-task) suite IT "$start_failure"; task='' ;;
  torn) suite IT "$start_failure"; printf '<testsuite>' >"$results/TEST-Torn.xml" ;;
  *) suite IT "$start_failure" ;;
esac
[ -z "$task" ] || echo "Execution failed for task '$task'."
exit 7
SH
# The runner's fixed pause before a retry is not under test; every other sleep is real.
mkdir "$tmp/bin"
# shellcheck disable=SC2016
printf '#!/bin/sh\n[ "$1" = 3 ] || exec /bin/sleep "$1"\n' >"$tmp/bin/sleep"
chmod +x "$tmp/fake-build" "$tmp/bin/sleep"
export PATH="$tmp/bin:$PATH"
cd "$tmp"
export SERVICE=openbank-fixture COUNT_FILE="$tmp/count" MODE DURATION=0
unset SERVICE_CI_JOB_STARTED_AT SERVICE_CI_JOB_TIMEOUT_MINUTES
controls=0

# expect <mode> <exit code> <attempts> <message>
expect() {
  local code=0 attempts
  MODE="$1"
  rm -f "$COUNT_FILE"
  bash "$runner" -- "$tmp/fake-build" >"$tmp/out" 2>&1 || code=$?
  attempts="$(cat "$COUNT_FILE")"
  if [ "$code" -ne "$2" ] || [ "$attempts" -ne "$3" ] || ! grep -Eq -- "$4" "$tmp/out"; then
    echo "$1: exit $code (want $2), $attempts attempt(s) (want $3), message wanted: $4" >&2
    cat "$tmp/out" >&2
    exit 1
  fi
  controls=$((controls + 1))
}

expect ebusy 0 2 'retrying this service build once\. First attempt elapsed: [0-9]+ s\. Quarkus Kafka Dev Services stack frame observed: yes\.'
expect persistent 7 2 'Quarkus Kafka Dev Services stack frame observed: no\.'
expect normal 1 1 'AssertionError'
expect prose 1 1 'failed elsewhere'
# A genuine failure next to an ETXTBSY one must stay red: the fixture's second attempt is green.
expect mixed 7 1 'Not retrying.*Other > t failed for another reason'
expect other-task 7 1 'Not retrying.*koverVerify failed without a recorded'
# Missing evidence is not evidence of an infrastructure failure.
expect no-evidence 7 1 'Not retrying.*test failed without a recorded'
expect no-task 7 1 'Not retrying.*names no failed Gradle task'
expect torn 7 1 'Not retrying.*TEST-Torn\.xml is not readable'
SERVICE='' expect ebusy 7 1 'Not retrying.*SERVICE does not name a module'

# Job time budget: 45 min limit, 5 min reserve.
export SERVICE_CI_JOB_TIMEOUT_MINUTES=45 SERVICE_CI_JOB_STARTED_AT DURATION=2
SERVICE_CI_JOB_STARTED_AT=$(($(date +%s) - 600))
expect ebusy 0 2 'retrying this service build once'
# One second of usable time is left when the first 2 s attempt ends.
SERVICE_CI_JOB_STARTED_AT=$(($(date +%s) - 2397))
expect ebusy 7 1 '::error::.*Not retrying: the first attempt took [0-9]+ s and the job has only [01] s left'
SERVICE_CI_JOB_STARTED_AT=$(($(date +%s) - 5000))
expect ebusy 7 1 'the job has only 0 s left'
DURATION=0
SERVICE_CI_JOB_STARTED_AT=soon expect ebusy 7 1 'job time budget is invalid'
SERVICE_CI_JOB_STARTED_AT='' expect ebusy 7 1 'job time budget is invalid'

# Wiring: without it the budget above is never applied in CI, and nothing would say so.
for name in _service-ci-push-lane.yml _service-ci-build.yml _service-ci-pr.yml; do
  python3 - "$workflows/$name" <<'PY'
import sys
import yaml
job = yaml.safe_load(open(sys.argv[1]))['jobs']['build']
steps = job['steps']
build = next(s for s in steps if s.get('name', '').startswith('Build + test'))
limit = build['env'].get('SERVICE_CI_JOB_TIMEOUT_MINUTES')
assert limit == str(job['timeout-minutes']), f"{sys.argv[1]}: budget {limit} != timeout-minutes {job['timeout-minutes']}"
record = next(s for s in steps if s.get('name') == 'Record service CI job start')
assert record.get('run') == 'echo "SERVICE_CI_JOB_STARTED_AT=$(date +%s)" >> "$GITHUB_ENV"', f'{sys.argv[1]}: job start is not recorded by the dedicated step'
assert steps.index(record) < steps.index(build), f'{sys.argv[1]}: job start must be recorded before the build'
stage = next(s for s in steps if s.get('name') == 'Stage trusted service CI step helpers')
assert 'SERVICE_CI_JOB_STARTED_AT' not in stage.get('run', ''), f'{sys.argv[1]}: job start must stay out of the closed staging recipe'
PY
  controls=$((controls + 1))
done

echo "SUBJECTS=$controls"
echo "retry-testcontainers-ebusy: $controls controls passed"
