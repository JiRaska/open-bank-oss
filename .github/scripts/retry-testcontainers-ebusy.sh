#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# Retry one service build only when Testcontainers could not execute its own
# start script (exit 126 / ETXTBSY). A normal test failure is never retried, not even
# when it happens in the same build as an ETXTBSY one.
#
# The retry is always the WHOLE build. Re-running only the failed classes would leave the
# module with partial coverage data and partial JUnit XML, because a Gradle Test task
# replaces both. So a retry needs about as long as the first attempt, and it is started
# only when the job still has that much time. Otherwise the step fails at once: a job
# killed by its time limit ends `cancelled`, with no result for the caller.
#
# Budget inputs (set by the workflow; both or neither):
#   SERVICE_CI_JOB_STARTED_AT       epoch seconds, recorded in the job's first own step
#   SERVICE_CI_JOB_TIMEOUT_MINUTES  the job's timeout-minutes
set -uo pipefail

if [ "${1:-}" = --self-test ]; then
  here="$(cd "$(dirname "$0")" && pwd)"
  bash "${here}/tests/test-retry-testcontainers-ebusy.sh"
  exit $?
fi
[ "${1:-}" = -- ] || { echo 'usage: retry-testcontainers-ebusy.sh -- command [args...]' >&2; exit 2; }
shift
[ "$#" -gt 0 ] || { echo 'missing command' >&2; exit 2; }

# Kept free for what surrounds the build: runner set-up before the recorded start, then the
# coverage report, evidence uploads and post-job steps.
RESERVE_SECONDS=300

# 0 = every failed Gradle task is a Test task of this module, and every failed test in it is
# the container-start error. Anything else, including unreadable evidence, refuses the retry.
only_ebusy_failures() {
  python3 - "$1" "${SERVICE:-}" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

log, service = Path(sys.argv[1]).read_text(errors='replace'), sys.argv[2]


def refuse(reason):
    print(f'Not retrying the ETXTBSY build: {reason}.')
    raise SystemExit(1)


if not re.fullmatch(r'openbank-[a-z0-9-]+', service):
    refuse('SERVICE does not name a module, so its test results cannot be read')
tasks = sorted(set(re.findall(r"Execution failed for task '([^']+)'", log)))
if not tasks:
    refuse('the log names no failed Gradle task')
for task in tasks:
    project, _, name = task.rpartition(':')
    results = Path(service, 'build/test-results', name)
    reports = sorted(results.glob('TEST-*.xml')) if project == f':{service}' else []
    failures = 0
    for report in reports:
        try:
            suite = ET.parse(report).getroot()
        except (ET.ParseError, OSError):
            refuse(f'{report} is not readable')
        for case in suite.iter('testcase'):
            for problem in [*case.findall('failure'), *case.findall('error')]:
                failures += 1
                if 'Container exited with code 126' not in (problem.text or ''):
                    refuse(f"{case.get('classname')} > {case.get('name')} failed for another reason")
    if not failures:
        refuse(f'{task} failed without a recorded container-start failure')
PY
}

# 0 = a second attempt as long as the first one still fits in the job.
retry_fits() {
  local first="$1" started="${SERVICE_CI_JOB_STARTED_AT:-}" minutes="${SERVICE_CI_JOB_TIMEOUT_MINUTES:-}" left
  [ -n "${started}${minutes}" ] || return 0 # no job limit, e.g. a local run
  if ! [[ "$started" =~ ^[1-9][0-9]{0,11}$ && "$minutes" =~ ^[1-9][0-9]{0,3}$ ]]; then
    echo '::error::Testcontainers start script hit ETXTBSY; not retrying because the job time budget is invalid.'
    return 1
  fi
  left=$((started + minutes * 60 - $(date +%s) - RESERVE_SECONDS))
  [ "$left" -lt "$first" ] || return 0
  printf '::error::Testcontainers start script hit ETXTBSY (infrastructure, not a test failure). Not retrying: the first attempt took %d s and the job has only %d s left for a retry. Re-run this job.\n' \
    "$first" "$((left > 0 ? left : 0))"
  return 1
}

log="$(mktemp)" || exit 2
trap 'rm -f "$log"' EXIT
first_attempt_start=$SECONDS
"$@" 2>&1 | tee "$log"
status=("${PIPESTATUS[@]}")
first_attempt_seconds=$((SECONDS - first_attempt_start))
if [ "${status[1]}" -ne 0 ]; then
  echo '::error::Could not retain the build output; refusing an unverified retry.' >&2
  exit "${status[1]}"
fi
[ "${status[0]}" -ne 0 ] || exit 0

if ! grep -Fq 'Container exited with code 126' "$log" \
   || ! grep -Fq 'Log output from the failed container:' "$log" \
   || ! grep -Fxq 'sh: /tmp/testcontainers_start.sh: Text file busy' <(sed -E 's/^.*Z //' "$log"); then
  exit "${status[0]}"
fi
only_ebusy_failures "$log" || exit "${status[0]}"
retry_fits "$first_attempt_seconds" || exit "${status[0]}"

kafka_dev_services_frame=no
if grep -Eq '^[[:space:]]*at io\.quarkus\.kafka\.client\.deployment\.DevServicesKafkaProcessor\.' "$log"; then
  kafka_dev_services_frame=yes
fi
printf '::warning::Testcontainers start script hit ETXTBSY; retrying this service build once. First attempt elapsed: %d s. Quarkus Kafka Dev Services stack frame observed: %s.\n' \
  "$first_attempt_seconds" "$kafka_dev_services_frame"
sleep 3
"$@"
