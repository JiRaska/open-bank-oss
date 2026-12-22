#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# A reconcile source miss must stop before Pact CLI setup/can-i-deploy. This fixture drives the
# real gate with a stubbed Broker that knows the pacticipant but has no exact version and no
# usable main-tagged source. No network, CLI, GitHub API, or GitOps mutation is possible here.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
real_python="$(command -v python3)"
export REAL_PYTHON="$real_python"
cat > "$tmp/bin/python3" <<'STUB'
#!/usr/bin/env bash
if [ "${1:-}" = ".github/scripts/verify-successful-service-ci.py" ]; then
  if [ "${2:-}" = "--names-no-committed-pact" ]; then
    echo "$*" >> "$SERVICE_CI_LOG"
    [ "${NAMES_PACT_MODE:-free}" = free ]
    exit $?
  fi
  if [ "${2:-}" = "--resolve-reconcile-sources" ]; then
    echo "$*" >> "$SERVICE_CI_LOG"
    if [ "${RESOLVER_MODE:-}" = quota ]; then
      # The real resolver's exit 4: GitHub refused a read for quota (403 + remaining=0).
      echo "::warning::reconcile source not evaluated: API quota exhausted, retry later" >&2
      exit 4
    fi
    if [ "${RESOLVER_MODE:-}" = contract-free ]; then
      # Every asked service proven at RESOLVER_SHA with no Pact version: no committed pact
      # names it, so the resolver marks it contract_free instead of refusing.
      resolved='{}'
      for svc in $(jq -r '.[]' <<< "${3:?}"); do
        resolved="$(jq -cn --argjson old "$resolved" --arg svc "$svc" --arg sha "$RESOLVER_SHA" \
          '$old + {($svc): {sha: $sha, run_id: "fixture-run", attempt: 1, contract_free: true}}')"
      done
      printf '%s\n' "$resolved"
      exit 0
    fi
    if [ "${RESOLVER_MODE:-}" = resolved-not-free ]; then
      # A forged/odd answer: a source for every service, but NOT marked contract_free.
      resolved='{}'
      for svc in $(jq -r '.[]' <<< "${3:?}"); do
        resolved="$(jq -cn --argjson old "$resolved" --arg svc "$svc" --arg sha "$RESOLVER_SHA" \
          '$old + {($svc): {sha: $sha, run_id: "fixture-run", attempt: 1}}')"
      done
      printf '%s\n' "$resolved"
      exit 0
    fi
    if [ "${RESOLVER_MODE:-}" = partial ]; then
      # The real resolver read every run and proved some services only: exit 3, proven half
      # on stdout. RESOLVER_UNRESOLVED names the services it found no source for.
      resolved='{}'; unresolved='[]'
      for svc in $(jq -r '.[]' <<< "${3:?}"); do
        if [[ " ${RESOLVER_UNRESOLVED:-} " == *" $svc "* ]]; then
          unresolved="$(jq -cn --argjson old "$unresolved" --arg svc "$svc" '$old + [$svc]')"
        else
          resolved="$(jq -cn --argjson old "$resolved" --arg svc "$svc" --arg sha "$RESOLVER_SHA" \
            '$old + {($svc): {sha: $sha, run_id: "fixture-run", attempt: 2}}')"
        fi
      done
      echo "::error::reconcile source refused: no source for ${RESOLVER_UNRESOLVED:-}" >&2
      jq -cn --argjson r "$resolved" --argjson u "${RESOLVER_FORGED_UNRESOLVED:-$unresolved}" \
        --argjson b "${RESOLVER_BUDGET_EXHAUSTED:-false}" \
        '{resolved: $r, unresolved: $u, budget_exhausted: $b}'
      exit 3
    fi
    if [ -z "${GH_TOKEN:-}" ] || [ "${RESOLVER_MODE:-failure}" != "success" ] || \
       [ -z "${RESOLVER_SHA:-}" ]; then
      echo "::error::no successful historical Services CI source" >&2
      exit 1
    fi
    resolved='{}'; unresolved='[]'
    for svc in $(jq -r '.[]' <<< "${3:?}"); do
      exact="$(EVENT_NAME=push PACT_WAIT_PER_SERVICE_SECONDS=0 \
        bash .github/scripts/probe-pact-version.sh "$svc" "$RESOLVER_SHA")"
      if [ "$exact" != "yes" ] && [[ "$svc" == *absent* ]]; then
        # Unregistered Pacticipant and no contract-free proof: the real resolver leaves it
        # unresolved (it demands an exact Pact version) rather than failing the whole set.
        unresolved="$(jq -cn --argjson old "$unresolved" --arg svc "$svc" '$old + [$svc]')"
        continue
      fi
      if [ "$exact" != "yes" ]; then
        echo "::error::resolver fixture has no exact Pact version" >&2
        exit 1
      fi
      resolved="$(jq -cn --argjson old "$resolved" --arg svc "$svc" \
        --arg sha "$RESOLVER_SHA" \
        '$old + {($svc): {sha: $sha, run_id: "fixture-run", attempt: 2}}')"
    done
    if [ "$unresolved" != '[]' ]; then
      jq -cn --argjson r "$resolved" --argjson u "$unresolved" \
        '{resolved: $r, unresolved: $u, budget_exhausted: false}'
      exit 3
    fi
    printf '%s\n' "$resolved"
    exit 0
  fi
  if [ "${2:-}" = "--verify-services" ]; then
    # Batch form: same per-service rules as the single form below, one call per gate run.
    echo "--verify-services" >> "$SERVICE_CI_BATCH_LOG"
    if [ "${SERVICE_CI_MODE:-success}" = quota ]; then
      echo "::warning::exact Services CI verification not evaluated: API quota exhausted" >&2
      exit 4
    fi
    if [ -z "${GH_TOKEN:-}" ] || [ "${SERVICE_CI_MODE:-success}" != "success" ]; then
      echo "::error::exact-main Services CI evidence is unavailable" >&2
      exit 1
    fi
    proven='{}'
    for svc in $(jq -r 'keys[]' <<< "${3:?}"); do
      if [[ " ${SERVICE_CI_MISSING:-} " == *" $svc "* ]]; then continue; fi
      sha="$(jq -r --arg svc "$svc" '.[$svc]' <<< "$3")"
      echo ".github/scripts/verify-successful-service-ci.py $svc $sha" >> "$SERVICE_CI_LOG"
      if [ -n "${SERVICE_CI_FAIL_SHA:-}" ] && [ "$sha" = "$SERVICE_CI_FAIL_SHA" ]; then continue; fi
      if [ -n "${SERVICE_CI_EXPECTED_SOURCE:-}" ] && [ "$sha" != "$SERVICE_CI_EXPECTED_SOURCE" ]; then continue; fi
      proven="$(jq -cn --argjson old "$proven" --arg svc "$svc" --arg sha "$sha" \
        '$old + {($svc): {sha: $sha, run_id: "fixture-run", attempt: 1}}')"
    done
    printf '%s\n' "$proven"
    exit 0
  fi
  echo "$*" >> "$SERVICE_CI_LOG"
  if [ -z "${GH_TOKEN:-}" ]; then
    echo "::error::GitHub token is unavailable" >&2
    exit 1
  fi
  if [ "${SERVICE_CI_MODE:-success}" != "success" ]; then
    echo "::error::exact-main Services CI evidence is unavailable" >&2
    exit 1
  fi
  if [ -n "${SERVICE_CI_FAIL_SHA:-}" ] && [ "${3:-}" = "$SERVICE_CI_FAIL_SHA" ]; then
    echo "::error::no successful exact-main Services CI attempt proves ${2:-} for ${3:-}" >&2
    exit 1
  fi
  if [ -n "${SERVICE_CI_EXPECTED_SOURCE:-}" ] && [ "${3:-}" != "$SERVICE_CI_EXPECTED_SOURCE" ]; then
    echo "::error::Services CI was not checked for the expected source SHA" >&2
    exit 1
  fi
  echo "verified exact-main service build and contract"
  exit 0
fi
exec "$REAL_PYTHON" "$@"
STUB
chmod +x "$tmp/bin/python3"
cat > "$tmp/bin/curl" <<'STUB'
#!/usr/bin/env bash
url="${@: -1}"
is_status=false
wire_status=false
for arg in "$@"; do
  [ "$arg" != "-w" ] || is_status=true
  [ "$arg" != "--write-out" ] || wire_status=true
done
if [ "$is_status" = true ]; then
  case "$url" in
    */versions/*)
      case "${BROKER_MODE:-known}" in
        mixed|mixed-late-absent|mixed-late-unavailable|push-mixed-source)
          if [[ "$url" == */pacticipants/openbank-good-service/* ]] || \
             { [ "$BROKER_MODE" != mixed ] && [ "$BROKER_MODE" != push-mixed-source ]; }; then
            echo 200
          else
            echo 404
          fi
          ;;
        push-fails|verified) echo 200 ;;
        unavailable) echo 503 ;;
        source-ready)
          if [[ "$url" == */versions/${RESOLVER_SHA:-unset} ]]; then echo 200; else echo 404; fi
          ;;
        *) echo 404 ;;
      esac
      ;;
    */pacticipants/*)
      case "${BROKER_MODE:-known}" in
        mixed|mixed-late-absent)
          if [[ "$url" == */pacticipants/openbank-good-service ]]; then echo 200; else echo 404; fi
          ;;
        mixed-late-unavailable)
          if [[ "$url" == */pacticipants/openbank-good-service ]]; then echo 200; else echo 503; fi
          ;;
        absent) echo 404 ;;
        verified) echo 200 ;;
        appears)
          calls=0
          [ ! -f "$BROKER_STATE_FILE" ] || calls="$(cat "$BROKER_STATE_FILE")"
          calls=$((calls + 1)); echo "$calls" > "$BROKER_STATE_FILE"
          if [ "$calls" -eq 1 ]; then echo 404; else echo 200; fi
          ;;
        *) echo 200 ;;
      esac
      ;;
    *) echo 000 ;;
  esac
else
  case "$url" in
    */environments) echo '{"_embedded":{"environments":[{"name":"sandbox"}]}}' ;;
    */latest-version/main) echo "{\"number\":\"${LATEST_MAIN_SHA:-${OLDER_SHA:-}}\"}" ;;
    */integrations)
      # Real brokers negotiate: without an explicit HAL Accept this fixture answers HTML.
      if ! printf '%s\n' "$@" | grep -Fxq 'Accept: application/hal+json'; then
        echo '<html>fixture-private-body</html>'
        [ "$wire_status" != true ] || printf '\nbroker-http-status:200'
        exit 0
      fi
      case "${INTEGRATIONS_MODE:-none}" in
        none) echo '{"_embedded":{"integrations":[{"consumer":{"name":"openbank-a"},"provider":{"name":"openbank-b"}}]}}' ;;
        some) echo '{"_embedded":{"integrations":[{"consumer":{"name":"openbank-a"},"provider":{"name":"openbank-stray-service"}}]}}' ;;
        malformed) echo '{"integrations":"fixture-private-body"}' ;;
        parse) echo '{"_embedded":{"integrations":[]}} fixture-private-body' ;;
        html) echo '<html>fixture-private-body</html>' ;;
        array) echo '[{"consumer":{"name":"fixture-private-body"}}]' ;;
        missing-frame) echo '{"_embedded":{"integrations":[]}}'; exit 0 ;;
        transport)
          echo 'fixture-private-curl-stderr' >&2
          if [ "$wire_status" = true ]; then printf '\nbroker-http-status:000'; fi
          exit 28
          ;;
        *)
          echo 'fixture-private-curl-stderr' >&2
          if [ "$wire_status" = true ]; then printf '\nbroker-http-status:503'; fi
          exit 22
          ;;
      esac
      if [ "$wire_status" = true ]; then printf '\nbroker-http-status:200'; fi
      ;;
    *) echo '{}' ;;
  esac
fi
STUB
chmod +x "$tmp/bin/curl"
cat > "$tmp/bin/pact-broker" <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$PACT_CLI_LOG"
if [ "$1" = "can-i-deploy" ]; then
  case "${PACT_CLI_MODE:-failure}" in
    success) echo "Computer says yes"; exit 0 ;;
    no-main-tag) echo "No version with tag main exists"; exit 1 ;;
    counterpart-not-deployed)
      echo "There is no verified pact: no version is currently recorded as deployed/released in this environment"
      exit 1
      ;;
  esac
  echo "pact verification failed"
  exit 1
fi
exit 0
STUB
chmod +x "$tmp/bin/pact-broker"

sha="0123456789abcdef0123456789abcdef01234567"
export PATH="$tmp/bin:$PATH"
export RECONCILE_SOURCE_REQUIRED=true
export EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule
export GITHUB_SHA="$sha" GITHUB_REPOSITORY=JiRaska/open-bank-oss
export SERVICES='["openbank-demo-service"]'
export IMAGE_TAGS='{"openbank-demo-service":"sandbox-01234567"}'
export IMAGE_DIGESTS='{"openbank-demo-service":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
export BUILD_IMAGE_TAG=sandbox-01234567
export GITHUB_REF=refs/heads/main
export INPUT_CODEPLOY=false INPUT_CODEPLOY_PACT_VERSIONS='{}'
export PACT_BROKER_URL=http://broker.invalid PACT_BROKER_USERNAME=fixture PACT_BROKER_PASSWORD=fixture
export GITHUB_OUTPUT="$tmp/output" GITHUB_STEP_SUMMARY="$tmp/summary"
export SERVICE_CI_LOG="$tmp/service-ci-log" SERVICE_CI_BATCH_LOG="$tmp/service-ci-batch-log" SERVICE_CI_MODE=success

if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/log" 2>&1; then
  echo "FAIL: source-less reconcile gate unexpectedly succeeded" >&2
  cat "$tmp/log" >&2
  exit 1
fi
if ! grep -q '^gate_ran=true$' "$GITHUB_OUTPUT" || ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT"; then
  echo "FAIL: reconcile source refusal did not emit the fail-closed outputs" >&2
  cat "$GITHUB_OUTPUT" >&2
  exit 1
fi
if ! grep -q 'no verified historical Services CI source' "$tmp/log"; then
  echo "FAIL: missing historical source was not identified in the gate output" >&2
  cat "$tmp/log" >&2
  exit 1
fi
if grep -q 'can-i-deploy (' "$tmp/log"; then
  echo "FAIL: Pact can-i-deploy was called without source evidence" >&2
  cat "$tmp/log" >&2
  exit 1
fi
echo "PASS: missing reconcile source emits deployable=[] and exits before Pact can-i-deploy"

# Reconcile is intentionally main-only. Even if an off-main dispatch has a valid-looking
# tag/digest map, it must not request Pact or emit deployable services.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
export GITHUB_REF=refs/heads/codex/feature
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/off-main-log" 2>&1; then
  echo "FAIL: off-main reconcile was accepted" >&2
  exit 1
fi
if ! grep -q 'only for a workflow run on refs/heads/main' "$tmp/off-main-log" || \
   ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   grep -q 'can-i-deploy (' "$tmp/off-main-log"; then
  echo "FAIL: off-main reconcile was not refused before a Pact verdict" >&2
  cat "$GITHUB_OUTPUT" "$tmp/off-main-log" >&2
  exit 1
fi
export GITHUB_REF=refs/heads/main
echo "PASS: off-main reconcile fails closed before Pact can-i-deploy"

# Duplicate JSON keys would otherwise be silently collapsed by jq while validating coverage.
# The strict image-source verifier must reject that proof before it probes Pact or can deploy.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
export IMAGE_TAGS='{"openbank-demo-service":"sandbox-01234567","openbank-demo-service":"sandbox-01234567"}'
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/bad-image-map-log" 2>&1; then
  echo "FAIL: duplicate build-push image-map keys were accepted" >&2
  cat "$tmp/bad-image-map-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'duplicate JSON object key' "$tmp/bad-image-map-log" || \
   grep -q 'can-i-deploy (' "$tmp/bad-image-map-log"; then
  echo "FAIL: malformed image-source proof did not fail closed before can-i-deploy" >&2
  cat "$GITHUB_OUTPUT" "$tmp/bad-image-map-log" >&2
  exit 1
fi
echo "PASS: duplicate image-map keys fail closed before Pact can-i-deploy"
export IMAGE_TAGS='{"openbank-demo-service":"sandbox-01234567"}'

# A missing Pacticipant has no durable source proof. A new Pact can be published after
# this gate and before the separate GitOps job mutates image pins, so reconcile must stop
# at the first 404. Exact Services CI cannot stand in for a Pact verdict.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$SERVICE_CI_LOG"
export BROKER_MODE=absent PACT_CLI="$tmp/bin/pact-broker" PACT_CLI_LOG="$tmp/cli-log"
: > "$PACT_CLI_LOG"
unset GH_TOKEN
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/absent-log" 2>&1; then
  echo "FAIL: reconcile accepted an absent Pacticipant without a durable Pact source" >&2
  cat "$tmp/absent-log" >&2
  exit 1
fi
# The resolver IS consulted now (it is the only thing that can prove "contract-free"), but with
# GH_TOKEN unset it proves nothing, so the whole set is refused before any Pact verdict.
if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   [ -s "$PACT_CLI_LOG" ] || \
   grep -q 'can-i-deploy (' "$tmp/absent-log"; then
  echo "FAIL: absent Pacticipant did not fail before downstream CI or Pact verdict" >&2
  cat "$GITHUB_OUTPUT" "$SERVICE_CI_LOG" "$PACT_CLI_LOG" "$tmp/absent-log" >&2
  exit 1
fi
echo "PASS: absent Pacticipant fails reconcile before CI, Pact verdict, or GitOps output"

# Even if a Pacticipant appears immediately after the first 404, the gate has already
# emitted an empty deployment set. It never carries the earlier absence to GitOps.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
rm -f "$tmp/participant-probes"
export BROKER_MODE=appears BROKER_STATE_FILE="$tmp/participant-probes" INPUT_CODEPLOY=false
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/late-registration-log" 2>&1; then
  echo "FAIL: late Pacticipant registration allowed a source-less reconcile" >&2
  cat "$tmp/late-registration-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   [ "$(cat "$BROKER_STATE_FILE")" != "1" ] || \
   grep -q 'can-i-deploy (' "$tmp/late-registration-log"; then
  echo "FAIL: absent-source refusal did not stop at the first Broker observation" >&2
  cat "$GITHUB_OUTPUT" "$BROKER_STATE_FILE" "$tmp/late-registration-log" >&2
  exit 1
fi
echo "PASS: late Pacticipant registration cannot make an initially absent source deployable"

# The co-deploy path runs the same source preflight and must fail before asking the
# combined matrix or producing deployable services.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
rm -f "$BROKER_STATE_FILE"
export EVENT_NAME=workflow_dispatch GITHUB_EVENT_NAME=workflow_dispatch INPUT_CODEPLOY=true
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/absent-codeploy-log" 2>&1; then
  echo "FAIL: co-deploy accepted an absent Pacticipant without source evidence" >&2
  cat "$tmp/absent-codeploy-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   grep -q 'can-i-deploy (' "$tmp/absent-codeploy-log"; then
  echo "FAIL: co-deploy did not fail closed before Pact matrix evaluation" >&2
  cat "$GITHUB_OUTPUT" "$tmp/absent-codeploy-log" >&2
  exit 1
fi
echo "PASS: co-deploy rejects absent Pacticipant before building its Pact matrix"

# A known absent service is not evidence that an independently proven peer is unsafe.
# Original full image-map coverage remains mandatory even when one source is refused.
run_mixed_case() {
  local order="$1" mode="$2" atomic="$3" trust_failure="$4"
  export SERVICES="$order" BROKER_MODE="$mode" INPUT_CODEPLOY="$atomic"
  export INPUT_CODEPLOY_PACT_VERSIONS='{}' RECONCILE_SOURCE_REQUIRED=true
  export EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule GITHUB_SHA="$sha"
  [ "$atomic" != true ] || export EVENT_NAME=workflow_dispatch GITHUB_EVENT_NAME=workflow_dispatch
  export GH_TOKEN=fixture SERVICE_CI_MODE=success SERVICE_CI_EXPECTED_SOURCE="$sha"
  export IMAGE_TAGS='{"openbank-good-service":"sandbox-01234567","openbank-absent-service":"sandbox-01234567"}'
  export IMAGE_DIGESTS='{"openbank-good-service":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","openbank-absent-service":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}'
  export BUILD_IMAGE_TAG=sandbox-01234567 PACT_CLI_MODE=success
  export PACT_WAIT_PER_SERVICE_SECONDS=0 PACT_WAIT_BUDGET_SECONDS=0
  case "$trust_failure" in
    image) export IMAGE_TAGS='{"openbank-good-service":"sandbox-01234567"}' ;;
    ci) export SERVICE_CI_MODE=failure ;;
    pact) export PACT_CLI_MODE=failure ;;
  esac
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"
  : > "$SERVICE_CI_LOG"; : > "$PACT_CLI_LOG"
  resolver_mode=success
  [ "$trust_failure" != ci ] || resolver_mode=failure
  if RESOLVER_MODE="$resolver_mode" RESOLVER_SHA="$sha" bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/mixed-log" 2>&1; then
    echo "FAIL: source-refused reconcile must remain visibly unsuccessful" >&2
    cat "$tmp/mixed-log" >&2; exit 1
  fi
  if [ "$atomic" = true ] || [ "$trust_failure" != none ] || [ "$mode" = absent ] || [ "$mode" = mixed-late-unavailable ]; then
    if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT"; then
      echo "FAIL: atomic or hard trust failure did not empty the deployment set" >&2
      cat "$GITHUB_OUTPUT" "$tmp/mixed-log" >&2; exit 1
    fi
    if [ "$mode" != mixed-late-unavailable ] && [ "$trust_failure" != pact ] && \
       grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
      echo "FAIL: atomic/source/image refusal reached Pact can-i-deploy" >&2
      cat "$PACT_CLI_LOG" >&2; exit 1
    fi
    if [ "$trust_failure" = image ] && [ -s "$SERVICE_CI_LOG" ]; then
      echo "FAIL: malformed full image map reached service source checks" >&2; exit 1
    fi
  else
    if ! grep -q '^deployable=\["openbank-good-service"\]$' "$GITHUB_OUTPUT" || \
       ! grep -q '^blocked=\["openbank-absent-service"\]$' "$GITHUB_OUTPUT" || \
       ! grep -F -- "--pacticipant openbank-good-service --version $sha" "$PACT_CLI_LOG" >/dev/null || \
       ! grep -F -- "verify-successful-service-ci.py openbank-good-service $sha" "$SERVICE_CI_LOG" >/dev/null || \
       ! grep -q 'NOT_ASKED' "$GITHUB_STEP_SUMMARY"; then
      echo "FAIL: absent Pacticipant starved its fully proven peer or lost refusal evidence" >&2
      cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$SERVICE_CI_LOG" "$tmp/mixed-log" >&2; exit 1
    fi
  fi
  if [ "$mode" = mixed ] && grep -q 'verify-successful-service-ci.py openbank-absent-service' "$SERVICE_CI_LOG"; then
    echo "FAIL: known absent service reached the successful-source verifier" >&2; exit 1
  fi
  if [ "$trust_failure" = pact ] && \
     ! grep -F -- "--pacticipant openbank-good-service --version $sha" "$PACT_CLI_LOG" >/dev/null; then
    echo "FAIL: independent peer bypassed its own failed Pact verdict" >&2; exit 1
  fi
  if grep -q -- '--pacticipant openbank-absent-service' "$PACT_CLI_LOG"; then
    echo "FAIL: Pact CLI was asked about an unproven service" >&2; exit 1
  fi
  echo "PASS: mixed source case $mode / atomic=$atomic / trust=$trust_failure / $order"
}
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed false none
run_mixed_case '["openbank-absent-service","openbank-good-service"]' mixed false none
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed true none
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed false image
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed false ci
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed false pact
run_mixed_case '["openbank-good-service","openbank-absent-service"]' absent false none
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed-late-absent false none
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed-late-absent true none
run_mixed_case '["openbank-good-service","openbank-absent-service"]' mixed-late-unavailable false none
# Restore the original one-service fixture for the existing historical-source and push cases.
export SERVICES='["openbank-demo-service"]'
export INPUT_CODEPLOY=false EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule
export IMAGE_TAGS='{"openbank-demo-service":"sandbox-01234567"}'
export IMAGE_DIGESTS='{"openbank-demo-service":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
export SERVICE_CI_EXPECTED_SOURCE="" SERVICE_CI_MODE=success PACT_CLI_MODE=failure

# Positive integration path for #13070: the Broker's latest main-tagged source has changed
# service inputs and cannot describe this image, while an earlier successful Services CI
# SHA still has identical build inputs. Reconcile must discover that exact historical source,
# verify its exact Pact version, and pass that SHA (never latest/main) to can-i-deploy.
positive="$tmp/positive-repo"
mkdir -p "$positive/.github/scripts" "$positive/.github/workflows" \
  "$positive/openbank-demo-service/src/main"
for script in can-i-deploy-gate.sh probe-pact-version.sh pact-version-tree-equivalent.sh \
  resolve-can-i-deploy-selector.sh classify-can-i-deploy-block.sh verify-reconcile-image-map.py \
  runtime_resource_inputs.py library_dependency_graph.py; do
  cp "$root/.github/scripts/$script" "$positive/.github/scripts/$script"
done
printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n' \
  > "$positive/.github/workflows/auto-deploy.yml"
printf 'x\n' > "$positive/.github/workflows/Dockerfile.deploy"
printf 'plugins {}\n' > "$positive/openbank-demo-service/build.gradle.kts"
printf 'class Example\n' > "$positive/openbank-demo-service/src/main/Example.kt"
(
  cd "$positive"
  # run-gates.py exports a private checkout index to each gate. This throwaway repo must use
  # its own index so an earlier fixture cannot leave blobs from another object database here.
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR
  git init -q
  git config user.email fixture@example.test
  git config user.name fixture
  git config commit.gpgsign false
  git add .github openbank-demo-service
  git commit -qm 'base build with published pact'
  OLDER_SHA="$(git rev-parse HEAD)"
  printf 'changed source\n' > openbank-demo-service/src/main/Example.kt
  git add openbank-demo-service/src/main/Example.kt
  git commit -qm 'later source build without matching reconcile image'
  LATEST_MAIN_SHA="$(git rev-parse HEAD)"
  printf 'class Example\n' > openbank-demo-service/src/main/Example.kt
  git add openbank-demo-service/src/main/Example.kt
  git commit -qm 'source reverted to earlier successful build'
  mkdir -p docs
  printf 'operational note\n' > docs/note.md
  git add docs/note.md
  git commit -qm 'unrelated documentation change'
  CURRENT_SHA="$(git rev-parse HEAD)"

  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  : > "$SERVICE_CI_LOG"
  export OLDER_SHA CURRENT_SHA
  export GITHUB_SHA="$CURRENT_SHA" GITHUB_REF=refs/heads/main
  # The positive scenario is isolated in this subshell; restore the push scenario below.
  # shellcheck disable=SC2030
  export EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule
  # shellcheck disable=SC2030
  export GH_TOKEN=fixture-token BROKER_MODE=source-ready LATEST_MAIN_SHA
  export SERVICE_CI_MODE=success SERVICE_CI_EXPECTED_SOURCE="$OLDER_SHA"
  export RESOLVER_MODE=success RESOLVER_SHA="$OLDER_SHA"
  export IMAGE_TAGS="{\"openbank-demo-service\":\"sandbox-${CURRENT_SHA:0:8}\"}"
  export IMAGE_DIGESTS='{"openbank-demo-service":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
  export BUILD_IMAGE_TAG="sandbox-${CURRENT_SHA:0:8}"
  if ! PACT_CLI_MODE=success bash .github/scripts/can-i-deploy-gate.sh >"$tmp/positive-log" 2>&1; then
    echo "FAIL: equivalent older-Pact source did not complete the positive gate" >&2
    cat "$tmp/positive-log" "$PACT_CLI_LOG" "$SERVICE_CI_LOG" >&2
    exit 1
  fi
  if ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     ! grep -F -- "--resolve-reconcile-sources [\"openbank-demo-service\"] $CURRENT_SHA" "$SERVICE_CI_LOG" >/dev/null || \
     ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT"; then
    echo "FAIL: positive gate did not carry the exact equivalent Pact/CI SHA through" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$SERVICE_CI_LOG" "$tmp/positive-log" >&2
    exit 1
  fi

  # The existing non-push probe proves Git equivalence. Its ordinary per-service
  # verdict must still ask about that exact version without reconcile preflight.
  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  if ! RECONCILE_SOURCE_REQUIRED=false EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule \
     LATEST_MAIN_SHA="$OLDER_SHA" PACT_CLI_MODE=success \
     bash .github/scripts/can-i-deploy-gate.sh >"$tmp/push-equivalent-log" 2>&1 || \
     ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT"; then
    echo "FAIL: per-service verdict did not preserve the proven-equivalent exact version" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/push-equivalent-log" >&2
    exit 1
  fi

  # Explicit co-deploy keeps its separate exact-version matrix and equivalence proof.
  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  if ! RECONCILE_SOURCE_REQUIRED=false EVENT_NAME=workflow_dispatch GITHUB_EVENT_NAME=workflow_dispatch \
     INPUT_CODEPLOY=true INPUT_CODEPLOY_PACT_VERSIONS="{\"openbank-demo-service\":\"$OLDER_SHA\"}" \
     PACT_CLI_MODE=success bash .github/scripts/can-i-deploy-gate.sh >"$tmp/codeploy-exact-log" 2>&1 || \
     ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT"; then
    echo "FAIL: explicit co-deploy exact-version behavior changed" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/codeploy-exact-log" >&2
    exit 1
  fi

  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  if ! RECONCILE_SOURCE_REQUIRED=false EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule \
     LATEST_MAIN_SHA="$OLDER_SHA" PACT_CLI_MODE=counterpart-not-deployed \
     bash .github/scripts/can-i-deploy-gate.sh >"$tmp/equivalent-counterpart-log" 2>&1 || \
     ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT"; then
    echo "FAIL: proven-equivalent source lost the existing counterpart-not-deployed policy" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/equivalent-counterpart-log" >&2
    exit 1
  fi

  # The Broker holds a Pact version for the current SHA, but push Services CI is
  # path-scoped and never built the service on this docs-only commit. Reconcile must not
  # refuse forever: it resolves the earlier exact successful source and deploys on it.
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if ! BROKER_MODE=verified SERVICE_CI_FAIL_SHA="$CURRENT_SHA" SERVICE_CI_EXPECTED_SOURCE="" \
     RESOLVER_MODE=success RESOLVER_SHA="$OLDER_SHA" PACT_CLI_MODE=success \
     bash .github/scripts/can-i-deploy-gate.sh >"$tmp/tip-without-ci-log" 2>&1 || \
     ! grep -F -- "--resolve-reconcile-sources [\"openbank-demo-service\"] $CURRENT_SHA" "$SERVICE_CI_LOG" >/dev/null || \
     ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT"; then
    echo "FAIL: Pact at current SHA without exact Services CI did not fall back to the historical source" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$SERVICE_CI_LOG" "$tmp/tip-without-ci-log" >&2
    exit 1
  fi
  echo "PASS: Pact at current SHA without exact Services CI deploys on the resolved earlier source"

  # Same shape, but no earlier proof exists either: still fail closed before any verdict.
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if BROKER_MODE=verified SERVICE_CI_FAIL_SHA="$CURRENT_SHA" SERVICE_CI_EXPECTED_SOURCE="" \
     RESOLVER_MODE=failure PACT_CLI_MODE=success \
     bash .github/scripts/can-i-deploy-gate.sh >"$tmp/tip-without-ci-none-log" 2>&1; then
    echo "FAIL: missing exact and historical Services CI evidence was accepted" >&2
    cat "$GITHUB_OUTPUT" "$tmp/tip-without-ci-none-log" >&2
    exit 1
  fi
  if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
    echo "FAIL: unproven fallback reached a Pact verdict or emitted deployable services" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/tip-without-ci-none-log" >&2
    exit 1
  fi
  echo "PASS: no exact and no historical Services CI evidence still fails closed"

  # Exact Services CI proof for a whole batch costs ONE verifier call, not one per
  # service: the per-service form re-listed every job of the run (~45 s each) and a
  # 12-service reconcile ran out its 10-minute job timeout before deploying anything.
  (
    batch_services='["openbank-a-service","openbank-b-service","openbank-c-service"]'
    IMAGE_TAGS="$(jq -cn --arg t "$BUILD_IMAGE_TAG" \
      '{"openbank-a-service":$t,"openbank-b-service":$t,"openbank-c-service":$t}')"
    IMAGE_DIGESTS="$(jq -cn '{"openbank-a-service":("sha256:"+("a"*64)),
      "openbank-b-service":("sha256:"+("b"*64)),"openbank-c-service":("sha256:"+("c"*64))}')"
    export IMAGE_TAGS IMAGE_DIGESTS
    : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
    : > "$SERVICE_CI_BATCH_LOG"
    if ! SERVICES="$batch_services" BROKER_MODE=verified SERVICE_CI_FAIL_SHA="" \
       SERVICE_CI_EXPECTED_SOURCE="" RESOLVER_MODE=failure PACT_CLI_MODE=success \
       bash .github/scripts/can-i-deploy-gate.sh >"$tmp/batch-exact-log" 2>&1 || \
       [ "$(wc -l < "$SERVICE_CI_BATCH_LOG" | tr -d ' ')" != 1 ] || \
       [ "$(grep -c -- 'verify-successful-service-ci.py openbank-' "$SERVICE_CI_LOG")" != 3 ] || \
       grep -q -- '--resolve-reconcile-sources' "$SERVICE_CI_LOG" || \
       ! grep -q '^deployable=\["openbank-a-service","openbank-b-service","openbank-c-service"\]$' "$GITHUB_OUTPUT"; then
      echo "FAIL: exact Services CI proof for a batch was not a single verifier call" >&2
      cat "$GITHUB_OUTPUT" "$SERVICE_CI_BATCH_LOG" "$SERVICE_CI_LOG" "$tmp/batch-exact-log" >&2
      exit 1
    fi
  )
  echo "PASS: exact Services CI proof for three services is one batch verifier call"
)
echo "PASS: mid-history source recovery selects exact successful CI/Pact SHA over a mismatched latest-main version"

# One service without a proven source must not strand its proven peer (2026-11-11..13: a
# sanctions-service fix sat undeployed for two days because anacredit and card-issuance had no
# Services CI source, and the batch resolver refused the whole reconcile). The resolver now
# answers exit 3 with the proven half; the gate refuses only the named member.
(
  cd "$positive"
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR
  mkdir -p openbank-stray-service/src/main
  printf 'plugins {}\n' > openbank-stray-service/build.gradle.kts
  printf 'class Stray\n' > openbank-stray-service/src/main/Stray.kt
  git add openbank-stray-service
  git commit -qm 'a service no Services CI run has ever built'
  OLDER_SHA="$(git rev-list --max-parents=0 HEAD)"
  CURRENT_SHA="$(git rev-parse HEAD)"
  export OLDER_SHA CURRENT_SHA GITHUB_SHA="$CURRENT_SHA" GITHUB_REF=refs/heads/main
  export EVENT_NAME=schedule GITHUB_EVENT_NAME=schedule GH_TOKEN=fixture-token
  export BROKER_MODE=source-ready LATEST_MAIN_SHA="$OLDER_SHA" INPUT_CODEPLOY=false
  export SERVICES='["openbank-demo-service","openbank-stray-service"]'
  export SERVICE_CI_MODE=success SERVICE_CI_EXPECTED_SOURCE="$OLDER_SHA"
  export RESOLVER_MODE=partial RESOLVER_SHA="$OLDER_SHA" RESOLVER_UNRESOLVED=openbank-stray-service
  export IMAGE_TAGS="{\"openbank-demo-service\":\"sandbox-${CURRENT_SHA:0:8}\",\"openbank-stray-service\":\"sandbox-${CURRENT_SHA:0:8}\"}"
  export IMAGE_DIGESTS='{"openbank-demo-service":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","openbank-stray-service":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}'
  export BUILD_IMAGE_TAG="sandbox-${CURRENT_SHA:0:8}"
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  PACT_CLI_MODE=success bash .github/scripts/can-i-deploy-gate.sh >"$tmp/partial-log" 2>&1 || true
  if ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -q '^blocked=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -F -- "--pacticipant openbank-demo-service --version $OLDER_SHA" "$PACT_CLI_LOG" >/dev/null || \
     grep -q -- '--pacticipant openbank-stray-service' "$PACT_CLI_LOG" || \
     ! grep -q 'reconcile source refused for openbank-stray-service' "$tmp/partial-log"; then
    echo "FAIL: an unresolved service stranded its proven peer, or was itself let through" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$SERVICE_CI_LOG" "$tmp/partial-log" >&2
    exit 1
  fi
  echo "PASS: unresolved reconcile source refuses only its own member; the proven peer deploys"

  # Budget exhaustion (2026-11-14): same per-member refusal, but the reason must say the service
  # was NOT REACHED, not that it has no source, or an operator chases a missing build.
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  RESOLVER_BUDGET_EXHAUSTED=true PACT_CLI_MODE=success \
    bash .github/scripts/can-i-deploy-gate.sh >"$tmp/budget-log" 2>&1 || true
  if ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -q '^blocked=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -q 'refused for openbank-stray-service: not reached before the source-resolution time budget ran out' "$tmp/budget-log"; then
    echo "FAIL: a budget-exhausted remainder was not refused per member with its own reason" >&2
    cat "$GITHUB_OUTPUT" "$tmp/budget-log" >&2
    exit 1
  fi
  echo "PASS: budget-exhausted remainder is refused per member as not-reached; the proven peer deploys"

  # API quota (run 43687091057, 2026-11-15): the resolver could not READ the evidence. Still
  # deploy nothing, but say "not evaluated, retry later", never "no verified source".
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if RESOLVER_MODE=quota PACT_CLI_MODE=success \
       bash .github/scripts/can-i-deploy-gate.sh >"$tmp/quota-log" 2>&1 || \
     ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
     ! grep -q '^source_transient=true$' "$GITHUB_OUTPUT" || \
     ! grep -q '^GATE_VERDICT=NOT_EVALUATED$' "$tmp/quota-log" || \
     ! grep -q 'reconcile source NOT EVALUATED: the GitHub API quota ran out' "$tmp/quota-log" || \
     ! grep -q 'retry later' "$GITHUB_STEP_SUMMARY" || \
     grep -q 'no verified historical Services CI source' "$tmp/quota-log" || \
     grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
    echo "FAIL: an API-quota refusal was reported as a missing source, or deployed something" >&2
    cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$tmp/quota-log" >&2
    exit 1
  fi
  echo "PASS: API-quota refusal is NOT_EVALUATED / retry later, deploys nothing, and never claims no source"

  # Contract-free service (openbank-anacredit-service, 2026-11-14..15): no committed pact names
  # it, so Services CI never publishes a Pact version and the exact-version rule refused it on
  # every tick. The resolver marks it contract_free; the gate deploys it only if the broker,
  # re-read now, holds no integration for it either. No can-i-deploy question exists to ask.
  export SERVICES='["openbank-stray-service"]' BROKER_MODE=known RESOLVER_SHA="$CURRENT_SHA"
  export IMAGE_TAGS="{\"openbank-stray-service\":\"sandbox-${CURRENT_SHA:0:8}\"}"
  export IMAGE_DIGESTS='{"openbank-stray-service":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}'
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if ! RESOLVER_MODE=contract-free INTEGRATIONS_MODE=none PACT_CLI_MODE=failure \
       bash .github/scripts/can-i-deploy-gate.sh >"$tmp/contract-free-log" 2>&1 || \
     ! grep -q '^deployable=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -q 'openbank-stray-service has no integration in the broker' "$tmp/contract-free-log" || \
     grep -q -- '--pacticipant openbank-stray-service' "$PACT_CLI_LOG"; then
    echo "FAIL: a proven contract-free service was not deployed, or was asked a Pact question" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/contract-free-log" >&2
    exit 1
  fi
  echo "PASS: contract-free service with green CI and no broker integration deploys without a Pact version"
  for integ in some malformed parse html array fail transport missing-frame; do
    : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
    integ_log="$tmp/contract-free-$integ-log"
    if RESOLVER_MODE=contract-free INTEGRATIONS_MODE="$integ" PACT_CLI_MODE=success \
         bash .github/scripts/can-i-deploy-gate.sh >"$integ_log" 2>&1 || \
       ! grep -Fxq 'deployable=[]' "$GITHUB_OUTPUT" || \
       ! grep -Fq 'reconcile source refused for openbank-stray-service: contract-free source' "$integ_log" || \
       grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
      echo "FAIL: contract-free source did not fail closed for broker integrations answer '$integ'" >&2
      exit 1
    fi
    case "$integ" in
      some) diagnostic= ;;
      malformed) diagnostic='unexpected JSON schema' ;;
      parse) diagnostic= ; shape='JSON parse or evaluation failure \(bytes=[0-9]+ json=no lead=json-open\)' ;;
      html) diagnostic= ; shape='JSON parse or evaluation failure \(bytes=[0-9]+ json=no lead=angle\)' ;;
      array) diagnostic= ; shape='JSON parse or evaluation failure \(bytes=[0-9]+ json=array keys=\[\]\)' ;;
      fail) diagnostic='HTTP 503' ;;
      transport) diagnostic='transport (curl exit 28)' ;;
      missing-frame) diagnostic='invalid HTTP status frame' ;;
    esac
    if [ -n "${shape:-}" ] && ! grep -Eq "^::notice::Broker integrations unavailable: ${shape}\$" "$integ_log"; then
      echo "FAIL: broker integrations parse diagnostic lacks the body shape for '$integ'" >&2
      cat "$integ_log" >&2
      exit 1
    fi
    shape=
    if { [ -n "$diagnostic" ] && ! grep -Fxq "::notice::Broker integrations unavailable: $diagnostic" "$integ_log"; } || \
       grep -Fq 'fixture-private-' "$integ_log"; then
      echo "FAIL: incomplete or unsanitized broker integrations diagnostic for '$integ'" >&2
      exit 1
    fi
  done
  echo "PASS: contract-free broker refusals retain sanitized diagnostics and stop before Pact"

  # FIRST DEPLOY of a contract-free service (openbank-fetch-broker, 2026-12-01): no committed pact
  # names it, so it is NOT a Pacticipant (every broker probe answers 404 -> `absent`). Reconcile
  # used to refuse that on sight, so such a service could only ever be deployed by a push.
  # It must now reach the resolver, and deploy only on a contract_free proof + integrations none.
  export BROKER_MODE=absent
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if ! RESOLVER_MODE=contract-free INTEGRATIONS_MODE=none PACT_CLI_MODE=failure \
       bash .github/scripts/can-i-deploy-gate.sh >"$tmp/first-deploy-log" 2>&1 || \
     ! grep -q '^deployable=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     grep -q -- '--pacticipant openbank-stray-service' "$PACT_CLI_LOG"; then
    echo "FAIL: first deploy of a contract-free, unregistered service was refused or asked a Pact question" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/first-deploy-log" >&2
    exit 1
  fi
  echo "PASS: first deploy, no Pacticipant, no committed pact, green CI -> deployable without a Pact version"
  # ...and every way of not being provably contract-free must still refuse, with no Pact verdict.
  for neg in "contract-free some" "contract-free malformed" "contract-free fail" "resolved-not-free none" "partial none"; do
    set -- $neg
    : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
    RESOLVER_MODE="$1" INTEGRATIONS_MODE="$2" RESOLVER_UNRESOLVED=openbank-stray-service PACT_CLI_MODE=success \
      bash .github/scripts/can-i-deploy-gate.sh >"$tmp/first-deploy-neg-log" 2>&1 && rc_neg=0 || rc_neg=$?
    if [ "$rc_neg" -eq 0 ] || grep -q '^deployable=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
       grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
      echo "FAIL: unregistered service deployed although it is not provably contract-free ($neg)" >&2
      cat "$GITHUB_OUTPUT" "$tmp/first-deploy-neg-log" >&2
      exit 1
    fi
  done
  echo "PASS: unregistered service with a committed pact, a broker integration, or no contract_free proof is still refused"
  export BROKER_MODE=known
  export SERVICES='["openbank-demo-service","openbank-stray-service"]' RESOLVER_SHA="$OLDER_SHA"

  # A partial answer that does not exactly partition the request is not trusted.
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"
  if RESOLVER_FORGED_UNRESOLVED='["openbank-stray-service","openbank-invented-service"]' PACT_CLI_MODE=success \
       bash .github/scripts/can-i-deploy-gate.sh >"$tmp/partial-forged-log" 2>&1 || \
     grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
     grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
    echo "FAIL: a malformed partial resolver answer was trusted" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/partial-forged-log" >&2
    exit 1
  fi
  echo "PASS: a partial resolver answer that does not partition the request refuses the whole set"
)


# The push lane shares the block-classification/reporting path. Exercise it on Bash 3.2 too:
# the JSON-backed class/reason maps must preserve the REGRESSION label without associative arrays.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
# shellcheck disable=SC2031
export RECONCILE_SOURCE_REQUIRED=false EVENT_NAME=push GITHUB_EVENT_NAME=push INPUT_CODEPLOY=false BROKER_MODE=push-fails
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-log" 2>&1; then
  echo "FAIL: intentionally failed push-lane Pact verdict returned success" >&2
  cat "$tmp/push-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'openbank-demo-service.*REGRESSION' "$GITHUB_STEP_SUMMARY" || \
   ! grep -q 'pact FAILED verification' "$GITHUB_STEP_SUMMARY"; then
  echo "FAIL: push-lane JSON block maps lost the failure class or reason" >&2
  cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$tmp/push-log" >&2
  exit 1
fi
echo "PASS: push-lane JSON block maps retain REGRESSION class and reason under Bash 3.2"

# A no-contract service remains deployable on ordinary pushes. The reconcile-only
# fail-closed rule above must not turn this documented first-deploy path into a deadlock.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$PACT_CLI_LOG"
export RECONCILE_SOURCE_REQUIRED=false EVENT_NAME=push GITHUB_EVENT_NAME=push BROKER_MODE=absent
if ! bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-absent-log" 2>&1; then
  echo "FAIL: ordinary push blocked a service with no Pacticipant" >&2
  cat "$tmp/push-absent-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'has no contracts in the broker .* deployable' "$tmp/push-absent-log" || \
   grep -q 'can-i-deploy openbank-demo-service' "$PACT_CLI_LOG"; then
  echo "FAIL: ordinary push changed the established no-contract behavior" >&2
  cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/push-absent-log" >&2
  exit 1
fi
echo "PASS: ordinary push keeps the documented no-contract deployment behavior"

# An older latest/main verdict is not evidence about the offered image. Keep the
# exact-version peer moving, while the missing source remains PENDING_BUILD and red.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$PACT_CLI_LOG"
export SERVICES='["openbank-demo-service","openbank-good-service"]'
export BROKER_MODE=push-mixed-source PACT_CLI_MODE=success PACT_WAIT_PER_SERVICE_SECONDS=0
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-stale-green-log" 2>&1; then
  echo "FAIL: older latest/main green authorized an image without exact or equivalent Pact source" >&2
  cat "$GITHUB_OUTPUT" "$tmp/push-stale-green-log" >&2
  exit 1
fi
if ! grep -q '^deployable=\["openbank-good-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q '^blocked=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'openbank-demo-service.*PENDING_BUILD' "$GITHUB_STEP_SUMMARY" || \
   ! grep -F -- "--pacticipant openbank-good-service --version $sha" "$PACT_CLI_LOG" >/dev/null; then
  echo "FAIL: stale-green refusal lost the block class or blocked the verified peer" >&2
  cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$PACT_CLI_LOG" "$tmp/push-stale-green-log" >&2
  exit 1
fi
echo "PASS: older latest/main green cannot authorize an unproved source; exact peer continues"

# An unavailable probe cannot borrow the older CLI verdict either, nor be relabelled
# as a pending build. No contract CLI question is made for an unobservable source.
export SERVICES='["openbank-demo-service"]' BROKER_MODE=unavailable
for event in push schedule; do
  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  export EVENT_NAME="$event" GITHUB_EVENT_NAME="$event"
  if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-unknown-log" 2>&1 || \
     ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
     ! grep -q '^GATE_VERDICT=NOT_EVALUATED$' "$tmp/push-unknown-log" || \
     ! grep -q 'openbank-demo-service.*UNKNOWN' "$GITHUB_STEP_SUMMARY" || \
     grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
    echo "FAIL: unavailable $event probe was not refused before the contract CLI" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/push-unknown-log" >&2
    exit 1
  fi
done
export EVENT_NAME=push GITHUB_EVENT_NAME=push
echo "PASS: unavailable push/schedule probe stays UNKNOWN / NOT_EVALUATED, nonzero, without a Pact verdict"

# The real probe emits only a full equivalent SHA. A malformed producer sentinel must
# still fail closed at the driver boundary instead of demoting to a latest/main green.
real_bash="$(command -v bash)"
export REAL_BASH="$real_bash"
cat > "$tmp/bin/bash" <<'STUB'
#!/bin/bash
if [ "${1:-}" = .github/scripts/probe-pact-version.sh ] && [ -n "${MALFORMED_PROBE:-}" ]; then
  printf '%s\n' "$MALFORMED_PROBE"
  exit 0
fi
exec "$REAL_BASH" "$@"
STUB
chmod +x "$tmp/bin/bash"
for malformed in equivalent:short "equivalent:$(printf '%040d' 0 | tr 0 A)"; do
  : > "$GITHUB_OUTPUT"
  : > "$GITHUB_STEP_SUMMARY"
  : > "$PACT_CLI_LOG"
  export MALFORMED_PROBE="$malformed" BROKER_MODE=known
  if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-malformed-log" 2>&1 || \
     ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
     ! grep -q '^GATE_VERDICT=NOT_EVALUATED$' "$tmp/push-malformed-log" || \
     grep -q '^can-i-deploy ' "$PACT_CLI_LOG"; then
    echo "FAIL: malformed source sentinel reached Pact or authorized the image" >&2
    cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/push-malformed-log" >&2
    exit 1
  fi
done
unset MALFORMED_PROBE
echo "PASS: malformed equivalence fails closed before Pact CLI"

# Preserve the separately declared ADR-0092 exception used by a registered service
# with no main-tagged version. This is policy, not a successful source verdict.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$PACT_CLI_LOG"
export BROKER_MODE=known PACT_CLI_MODE=no-main-tag
if ! bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/push-no-main-log" 2>&1 || \
   ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'no .main.-tagged version yet .* treating as deployable (ADR-0092)' "$tmp/push-no-main-log"; then
  echo "FAIL: the separate no-main-tag policy exception changed" >&2
  cat "$GITHUB_OUTPUT" "$tmp/push-no-main-log" >&2
  exit 1
fi
echo "PASS: existing no-main-tag policy exception remains unchanged"

# The counterpart-not-deployed exception also answers a question about a particular
# version. It cannot authorize this image when that version belongs to different source.
: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$PACT_CLI_LOG"
export BROKER_MODE=known PACT_CLI_MODE=counterpart-not-deployed
if bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/missing-source-counterpart-log" 2>&1 || \
   ! grep -q '^deployable=\[\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'openbank-demo-service.*PENDING_BUILD' "$GITHUB_STEP_SUMMARY"; then
  echo "FAIL: counterpart-not-deployed exception authorized an unproved latest/main source" >&2
  cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/missing-source-counterpart-log" >&2
  exit 1
fi
echo "PASS: counterpart-not-deployed cannot discharge missing exact/equivalent source"

: > "$GITHUB_OUTPUT"
: > "$GITHUB_STEP_SUMMARY"
: > "$PACT_CLI_LOG"
export BROKER_MODE=verified
if ! bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/exact-counterpart-log" 2>&1 || \
   ! grep -q '^deployable=\["openbank-demo-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -F -- "--pacticipant openbank-demo-service --version $sha" "$PACT_CLI_LOG" >/dev/null; then
  echo "FAIL: exact source lost the existing counterpart-not-deployed policy" >&2
  cat "$GITHUB_OUTPUT" "$PACT_CLI_LOG" "$tmp/exact-counterpart-log" >&2
  exit 1
fi
echo "PASS: exact and proven-equivalent sources keep the existing counterpart policy"

# -- Completed-CI handoff (workflow_run, #19387): a contract-free service is deployable ---------
# Same proof as reconcile (no committed pact at the source commit and the tip, broker integrations
# `none` right now) plus exact-main Services CI at the source commit (all-green AND the service's
# build+contract jobs). Every other shape must stay refused as NOT_ASKED, never deployable.
export EVENT_NAME=workflow_run GITHUB_EVENT_NAME=workflow_run RECONCILE_SOURCE_REQUIRED=false
export SOURCE_COMMIT="fedcba9876543210fedcba9876543210fedcba98"
export SERVICES='["openbank-stray-service"]'
wr_run() { # <broker-mode> <integrations> <names-pact> <ci-mode> -> sets wr_rc
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"; : > "$SERVICE_CI_BATCH_LOG"
  wr_rc=0
  BROKER_MODE="$1" INTEGRATIONS_MODE="$2" NAMES_PACT_MODE="$3" SERVICE_CI_MODE="$4" PACT_CLI_MODE=failure \
    bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/wr-log" 2>&1 || wr_rc=$?
}
for broker in absent known; do
  wr_run "$broker" none free success
  if [ "$wr_rc" -ne 0 ] || ! grep -q '^deployable=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     ! grep -q -- "--names-no-committed-pact openbank-stray-service $SOURCE_COMMIT $sha" "$SERVICE_CI_LOG" || \
     [ ! -s "$SERVICE_CI_BATCH_LOG" ] || grep -q "^can-i-deploy" "$PACT_CLI_LOG"; then
    echo "FAIL: workflow_run did not deploy a proven contract-free service (broker=$broker rc=$wr_rc)" >&2
    cat "$GITHUB_OUTPUT" "$SERVICE_CI_LOG" "$tmp/wr-log" >&2
    exit 1
  fi
done
echo "PASS: workflow_run deploys a contract-free service without a Pact question"
for neg in "absent some free success" "absent fail free success" "absent malformed free success" \
           "absent none named success" "known none named success" \
           "absent none free failure" "absent none free unproven"; do
  set -- $neg
  if [ "$4" = unproven ]; then
    export SERVICE_CI_FAIL_SHA="$SOURCE_COMMIT"; wr_run "$1" "$2" "$3" success; unset SERVICE_CI_FAIL_SHA
  else
    wr_run "$1" "$2" "$3" "$4"
  fi
  if [ "$wr_rc" -eq 0 ] || grep -q '^deployable=\["openbank-stray-service"\]$' "$GITHUB_OUTPUT" || \
     grep -q "^can-i-deploy" "$PACT_CLI_LOG" || grep -qi 'manual dispatch' "$tmp/wr-log" "$GITHUB_STEP_SUMMARY" || \
     ! grep -q 'NOT_ASKED' "$GITHUB_STEP_SUMMARY"; then
    echo "FAIL: workflow_run contract-free refusal not NOT_ASKED / fail-closed ($neg, rc=$wr_rc)" >&2
    cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$tmp/wr-log" >&2
    exit 1
  fi
done
echo "PASS: workflow_run refuses (NOT_ASKED) on broker some/unknown, a committed pact, or unproven CI"

# Three services on one workflow_run: one good-service with a Pact verdict, two contract-free.
# The CI proof is ONE batched call, a service the call does not prove is refused alone, and an
# API-quota exit (4) is NOT_EVALUATED for the candidates only: the Pact-verdict service still deploys.
export SERVICES='["openbank-good-service","openbank-free-a-service","openbank-free-b-service"]'
wr3_run() { # <ci-mode> <missing> -> wr_rc
  : > "$GITHUB_OUTPUT"; : > "$GITHUB_STEP_SUMMARY"; : > "$PACT_CLI_LOG"; : > "$SERVICE_CI_LOG"; : > "$SERVICE_CI_BATCH_LOG"
  wr_rc=0
  BROKER_MODE=mixed INTEGRATIONS_MODE=none NAMES_PACT_MODE=free SERVICE_CI_MODE="$1" SERVICE_CI_MISSING="$2" \
    PACT_CLI_MODE=success bash "$root/.github/scripts/can-i-deploy-gate.sh" >"$tmp/wr3-log" 2>&1 || wr_rc=$?
}
wr3_run success ""
if [ "$wr_rc" -ne 0 ] || [ "$(wc -l < "$SERVICE_CI_BATCH_LOG" | tr -d ' ')" != 1 ] || \
   ! grep -q '^deployable=\["openbank-good-service","openbank-free-a-service","openbank-free-b-service"\]$' "$GITHUB_OUTPUT"; then
  echo "FAIL: three workflow_run services were not proven in one batched CI call (rc=$wr_rc)" >&2
  cat "$GITHUB_OUTPUT" "$SERVICE_CI_BATCH_LOG" "$tmp/wr3-log" >&2
  exit 1
fi
echo "PASS: workflow_run proves its contract-free candidates in ONE --verify-services call"
wr3_run success "openbank-free-b-service"
if [ "$wr_rc" -eq 0 ] || [ "$(wc -l < "$SERVICE_CI_BATCH_LOG" | tr -d ' ')" != 1 ] || \
   ! grep -q '^deployable=\["openbank-good-service","openbank-free-a-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'openbank-free-b-service.*NOT_ASKED' "$GITHUB_STEP_SUMMARY"; then
  echo "FAIL: a service missing from the batch result was not refused on its own" >&2
  cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$tmp/wr3-log" >&2
  exit 1
fi
echo "PASS: a candidate the batch does not prove is refused alone; the others continue"
wr3_run quota ""
if [ "$wr_rc" -eq 0 ] || ! grep -q '^deployable=\["openbank-good-service"\]$' "$GITHUB_OUTPUT" || \
   ! grep -q 'openbank-free-a-service.*NOT_EVALUATED' "$GITHUB_STEP_SUMMARY" || \
   ! grep -q 'openbank-free-b-service.*NOT_EVALUATED' "$GITHUB_STEP_SUMMARY" || \
   grep -q 'blocked — `NOT_ASKED`' "$GITHUB_STEP_SUMMARY" || ! grep -q '^GATE_VERDICT=NOT_EVALUATED$' "$tmp/wr3-log"; then
  echo "FAIL: API quota on the CI proof was not NOT_EVALUATED per candidate, or blocked a Pact-verdict service" >&2
  cat "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY" "$tmp/wr3-log" >&2
  exit 1
fi
echo "PASS: API quota is NOT_EVALUATED (retry later) for the candidates only and blocks no other service"
