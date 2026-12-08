#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# Retry one service build only when Testcontainers could not execute its own
# start script (exit 126 / ETXTBSY). A normal test failure is never retried.
set -uo pipefail

if [ "${1:-}" = --self-test ]; then
  here="$(cd "$(dirname "$0")" && pwd)"
  bash "${here}/tests/test-retry-testcontainers-ebusy.sh"
  exit $?
fi
[ "${1:-}" = -- ] || { echo 'usage: retry-testcontainers-ebusy.sh -- command [args...]' >&2; exit 2; }
shift
[ "$#" -gt 0 ] || { echo 'missing command' >&2; exit 2; }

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

kafka_dev_services_frame=no
if grep -Eq '^[[:space:]]*at io\.quarkus\.kafka\.client\.deployment\.DevServicesKafkaProcessor\.' "$log"; then
  kafka_dev_services_frame=yes
fi
printf '::warning::Testcontainers start script hit ETXTBSY; retrying this service build once. First attempt elapsed: %d s. Quarkus Kafka Dev Services stack frame observed: %s.\n' \
  "$first_attempt_seconds" "$kafka_dev_services_frame"
sleep 3
"$@"
