#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Gate `deploy-pin-branch-contract` (ADR-0358): verify the tip of deploy/sandbox.
# The branch has no workflows of its own (a push there runs nothing), so the contract is
# checked twice: by publish-deploy-pin.py on the candidate before it is written, and here on
# every CI run against whatever the branch holds now, which is what catches a write that did
# not come through the publisher. Before the owner bootstraps the branch the corpus is
# UNRESOLVED, never a pass.
set -euo pipefail

branch="deploy/sandbox"

# Every network call here is bounded and retried once (#19350). Two different limits, because they
# catch different failures: git's low-speed abort stops a transfer that stalls once connected, and
# a per-attempt wall-clock limit stops a connect that never completes (a blackholed TCP SYN), which
# the low-speed check does not cover. The wall-clock limit is a portable watchdog (background job,
# sleep, kill), not `timeout(1)`, which macOS does not ship. A call that still fails is "could not
# look": GATE_VERDICT=NOT_EVALUATED and exit 1 -- red, never a pass, and not a contract finding.
# GATE_FETCH_CMD / GATE_LSREMOTE_CMD and the GATE_*_LIMIT / GATE_FETCH_RETRY_DELAY variables exist
# so the test can drive the failure path.
run_bounded() {
  local limit=$1 pid watchdog rc
  shift
  "$@" &
  pid=$!
  ( sleep "$limit"; kill -TERM "$pid" 2>/dev/null ) >/dev/null 2>&1 &
  watchdog=$!
  rc=0
  wait "$pid" || rc=$?
  kill "$watchdog" 2>/dev/null || true
  wait "$watchdog" 2>/dev/null || true
  return "$rc"
}

could_not_look() {
  echo "::error::deploy-pin-branch-contract: could not look: COULD NOT REACH THE REMOTE ($1) after 2 attempts; the pins were NOT checked (network failure, not a contract finding)"
  echo "GATE_VERDICT=NOT_EVALUATED"
  exit 1
}

LOWSPEED=(-c http.lowSpeedLimit=1000 -c http.lowSpeedTime=15)

fetch_bounded() {
  local attempt
  for attempt in 1 2; do
    # shellcheck disable=SC2086  # the stub command is a single word; plain `git` by default
    if run_bounded "${GATE_FETCH_LIMIT:-45}" ${GATE_FETCH_CMD:-git} "${LOWSPEED[@]}" fetch --quiet --no-tags "$@"; then
      return 0
    fi
    echo "::warning::git fetch $* failed (attempt ${attempt}/2)" >&2
    [ "$attempt" = 2 ] || sleep "${GATE_FETCH_RETRY_DELAY:-3}"
  done
  could_not_look "git fetch $*"
}

# Exit 0: the branch exists. Exit 2: the remote answered and the branch is not there (the
# pre-bootstrap state, meaning unchanged). Anything else, or no answer in time, is a failure to look.
status=1
for attempt in 1 2; do
  set +e
  # shellcheck disable=SC2086
  run_bounded "${GATE_LSREMOTE_LIMIT:-20}" ${GATE_LSREMOTE_CMD:-git} "${LOWSPEED[@]}" ls-remote --exit-code --heads origin "refs/heads/${branch}" >/dev/null 2>&1
  status=$?
  set -e
  if [ "$status" -eq 0 ] || [ "$status" -eq 2 ]; then break; fi
  echo "::warning::git ls-remote origin ${branch} exited ${status} (attempt ${attempt}/2)" >&2
  [ "$attempt" = 2 ] || sleep "${GATE_FETCH_RETRY_DELAY:-3}"
done
if [ "$status" -eq 2 ]; then
  exec python3 .github/scripts/check-deploy-pin-branch.py check \
    --head "refs/remotes/origin/${branch}" --allow-absent
elif [ "$status" -ne 0 ]; then
  could_not_look "git ls-remote origin ${branch} exited ${status}"
fi

# Ancestry against main needs main's history; the gate shard checks out shallow. A blobless
# unshallow brings every commit and fetches only the blobs the pin's manifests need.
if [ "$(git rev-parse --is-shallow-repository)" = true ]; then
  fetch_bounded --filter=blob:none --unshallow origin "+refs/heads/main:refs/remotes/origin/main"
else
  fetch_bounded origin "+refs/heads/main:refs/remotes/origin/main"
fi
fetch_bounded origin "+refs/heads/${branch}:refs/remotes/origin/${branch}"
exec python3 .github/scripts/check-deploy-pin-branch.py check --tip-only --state \
  --head "refs/remotes/origin/${branch}" --main refs/remotes/origin/main
