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
set +e
git ls-remote --exit-code --heads origin "refs/heads/${branch}" >/dev/null 2>&1
status=$?
set -e
if [ "$status" -eq 2 ]; then
  exec python3 .github/scripts/check-deploy-pin-branch.py check \
    --head "refs/remotes/origin/${branch}" --allow-absent
elif [ "$status" -ne 0 ]; then
  echo "::error::git ls-remote origin ${branch} exited ${status}; cannot verify the deploy branch"
  exit 1
fi

# Every network fetch is bounded and retried once (#19350): a stalled transfer is aborted by git's
# own low-speed check instead of hanging the gate, and a fetch that still fails is "could not
# look" (GATE_VERDICT=NOT_EVALUATED, non-zero): red, and never read as a contract finding or a pass.
# GATE_FETCH_RETRY_DELAY / GATE_FETCH_CMD exist so the self-test can drive the failure path.
fetch_bounded() {
  local attempt
  for attempt in 1 2; do
    if ${GATE_FETCH_CMD:-git} -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=15 fetch --quiet --no-tags "$@"; then
      return 0
    fi
    echo "::warning::git fetch $* failed (attempt ${attempt}/2)" >&2
    [ "$attempt" = 2 ] || sleep "${GATE_FETCH_RETRY_DELAY:-3}"
  done
  echo "::error::deploy-pin-branch-contract: could not look: COULD NOT FETCH '$*' after 2 attempts; the pins were NOT checked (network failure, not a contract finding)"
  echo "GATE_VERDICT=NOT_EVALUATED"
  exit 1
}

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
