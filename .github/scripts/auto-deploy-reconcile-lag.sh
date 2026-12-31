#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# ---------------------------------------------------------------------------------------
# Reconcile probe for the Auto-deploy pipeline (rules.yaml: deploy_reconcile).
#
# Prints a JSON array of deployable services whose *currently-deployed* gitops image tag
# is STALE relative to main — i.e. build-relevant source has landed on main since the
# commit that image was built from. The scheduled `changes` branch in auto-deploy.yml
# feeds this list back through the normal build-push -> can-i-deploy -> gitops-pr path.
#
# THE FAILURE THIS CATCHES
# The per-push auto-deploy run is ONE-SHOT. A service can be correctly detected, built and
# pushed, then blocked at the can-i-deploy contract gate by a *transient* verification lag
# — its own build wave republished its consumer pact, and the counterpart provider version
# then running in sandbox had not verified that pact yet (the provider's verification lands
# minutes later, on its own auto-deploy). The gate's "no verified pact between the latest
# main consumer and the version currently in sandbox" verdict is CORRECT at that instant,
# but nothing ever re-drives the deploy once the provider catches up: the service stays
# pinned to its stale image until a human hand-bumps gitops. That is exactly how #1990's
# notification-service change (V11 notification_preferences + /api/v1/preferences) built
# image sandbox-6de0d5e9 yet ran the pre-#1990 image until PR #2017 hand-bumped it — the
# broker now reports the pair verified/deployable, proving the block was a timing race, not
# a real contract break (issue #2020).
#
# WHY THIS IS NOT "weaken the gate"
# The gate is untouched: a service that is still genuinely blocked stays blocked (and keeps
# the #1420 left-behind escalation) on every reconcile tick. This only re-OFFERS a stranded
# service to the same gate, so it deploys the moment — and only the moment — the gate clears.
#
# DEPLOYABILITY IS DERIVED, NOT LISTED
# The candidate set is enumerated from the gitops manifests themselves (every `openbank-*
# :sandbox-*` image pin), intersected with the buildable fleet passed in RECONCILE_SERVICES.
# The list is NOT re-declared here: auto-deploy.yml's ALL_SERVICES already drifts
# (check-deploy-coverage.sh, #1205), so a second copy would add a second thing to drift —
# the workflow passes its own ALL_SERVICES straight through. The intersection matters: a
# service can carry a sandbox pin yet be built by a DIFFERENT pipeline and be absent from
# ALL_SERVICES (analytics-sink, developer-portal today); re-driving it through this build
# path would try to fast-jar a module the path cannot build. When RECONCILE_SERVICES is
# empty (standalone/test use) no allowlist is applied — every manifest service is a
# candidate, which is what the unit test exercises.
#
# STALE = the pinned commit and HEAD are NOT the same artifact for that service. "Same
# artifact" has exactly ONE definition in this repo, pact-version-tree-equivalent.sh (#3432):
# the service's own directory, the compile inputs of every openbank-libs* module and every
# `project(":…")` dependency, build-logic/, gradle/, root build config, Dockerfile.deploy and
# golden runtime inputs, compared as git tree objects, with an unrecognised path failing CLOSED
# (= lagging). This
# probe calls it instead of keeping a second path list, because the second list is what broke
# (#11597): it named only <svc>/src/main + a few build files, so a change that reached the
# image ONLY through a shared library, build-logic or the version catalog was invisible here.
# The push path does fan those out (libs-change-dependents.sh), but that run is one-shot: on
# 2026-09-29 both the #9145 (libs-domain src/main) and #10276 (build-logic) fan-out runs died
# in `Build + push` (attestation step timeout; fleet attestation gate) before can-i-deploy,
# and no reconcile tick could ever re-offer ledger, pinned at sandbox-a5fb1b4f, again. The
# service's own src/test is in scope too (its tree is compared whole): a provider's @State
# handlers live there, and the broker only learns them when that version is deployed.
#
# WAVE BEHAVIOUR. A single shared-library commit makes most of the fleet non-equivalent at
# once. RECONCILE_MAX (below) is what spreads that: oldest pin first, at most N per tick, the
# rest logged as deferred and picked up on a later tick (every 3h). The window ROTATES: a
# fixed oldest-first top-N starved everyone else, because a service the can-i-deploy gate
# keeps blocking stays lagging with the oldest pin and re-takes the same slot every tick
# (2026-10-02: the same 12 selected twice, treasury deferred >24h). Only app images move —
# the probe reads `openbank-*:sandbox-*` image fields, which exist solely in Deployment and
# Rollout manifests; no CNPG Cluster, and so no money-path database pod, is ever rewritten.
#
# PRIORITY: OWN-SOURCE DRIFT OUTRANKS MARKER DRIFT. The lagging set is split into two classes
# before the cap: CLASS 0 — never-deployed placeholder pins, and services whose OWN source
# tree (src/, app.py, requirements.txt) moved since the pin — a real behaviour change is
# running nowhere. CLASS 1 — everything else lagging only through markers (version.txt
# release bumps, Dockerfile, build files, shared libs): still re-driven, honouring #8127,
# but no behaviour difference is waiting on it. 2026-10-15 (MGM #12813): customer-edge's
# referralLink passthrough built fine, was blocked one tick by a transient PENDING_BUILD,
# then sat at the BACK of the rotation behind ~40 marker-lagging services for ~17h — its
# pin was the newest, so the oldest-first ranking kept deferring it. Code that is not
# running must not wait behind version strings that are. Class 0 fills the cap first
# (oldest pin first); class 1 takes the remaining slots through the same rotating window.
# This changes ORDER only: every lagging service is still re-driven, the gate is untouched,
# and the #8127 release-marker guarantee is preserved.
#
# Modules that are not Gradle modules (no build.gradle.kts at HEAD — the Python renderer)
# cannot be classified by the equivalence script, which would refuse them forever and
# re-drive them every tick. For those alone the probe keeps the push trigger's own globs.
#
# This is stable: a service re-driven to sandbox-<tip> is equivalent to tip by construction
# (identical commit), and stays equivalent while main moves through paths that cannot reach
# its image, so it does not loop. A pin that is not a real commit (placeholder such as sandbox-pending
# / sandbox-init) always counts as stale — it has never been deployed for real.
#
# Usage: auto-deploy-reconcile-lag.sh [gitops-root]
#   gitops-root defaults to openbank-infra/gitops/components
#   RECONCILE_SERVICES (env): space-separated buildable allowlist (auto-deploy's
#     ALL_SERVICES). When set, only these services are considered. When empty, no
#     allowlist filter is applied.
#   RECONCILE_TARGETS (env): optional, at most three exact service names to re-drive.
#     Targets must be in RECONCILE_SERVICES and have a sandbox image pin in GitOps.
#     This narrows candidates; it does not bypass stale-tree, hold, Pact, or freshness checks.
#   RECONCILE_HOLDS (env): space-separated services held by live main governance.
#     Excluded before the oldest-first cap, so a held service cannot consume a slot.
#   RECONCILE_REQUIRE_CI_EVIDENCE (env): "true" drops, BEFORE the cap, every lagging service
#     for which main has no finished Services CI build+contract at an equivalent source. The
#     gate refuses such a service anyway, after its image was built: on 2026-12-25 and 12-26 a
#     tick minutes after a shared-library merge built 12 images and had all 12 refused (#20299).
#     This only chooses what to build; the gate repeats the full proof. Evidence that cannot be
#     read leaves the selection as it was. Ignored for RECONCILE_TARGETS: an operator who names
#     a service gets the gate's own reason. Needs GH_TOKEN and GITHUB_REPOSITORY.
#   RECONCILE_OUTPUT (env): file that receives `evidence_pending=true` when services are behind
#     main but none can be offered. Never written when everything is up to date.
# Must run inside a full-history checkout (fetch-depth: 0) with main checked out. Any CWD
# inside that checkout works: the probe anchors itself at the repository root (a relative
# gitops-root argument is resolved against the caller's CWD first).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EQUIV="${SCRIPT_DIR}/pact-version-tree-equivalent.sh"
[ -f "$EQUIV" ] || { echo "::error::missing ${EQUIV} — cannot decide artifact equivalence" >&2; exit 2; }

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" \
  || { echo "::error::not inside a git checkout — run from the repository" >&2; exit 2; }
if [ -n "${1:-}" ]; then
  case "$1" in
    /*) GITOPS_ROOT="$1" ;;
    *)  GITOPS_ROOT="$(cd "$1" 2>/dev/null && pwd)" \
          || { echo "::error::gitops root '$1' does not exist" >&2; exit 2; } ;;
  esac
else
  GITOPS_ROOT="${REPO_ROOT}/openbank-infra/gitops/components"
fi
# A missing gitops root would make the grep below find nothing and print `[]` — "everything up
# to date" from a probe that never looked. Refuse instead.
[ -d "$GITOPS_ROOT" ] || { echo "::error::gitops root ${GITOPS_ROOT} is not a directory" >&2; exit 2; }
cd "$REPO_ROOT"
HEAD_SHA="$(git rev-parse HEAD)"
# Newline-delimited allowlist for O(1) membership tests; empty => no filter.
ALLOWLIST="$(tr -s ' \t' '\n' <<< "${RECONCILE_SERVICES:-}" | sed '/^$/d' | sort -u)"
TARGET_LIST="$(tr ' \t' '\n' <<< "${RECONCILE_TARGETS:-}" | sed '/^$/d')"
TARGET_COUNT="$(printf '%s\n' "$TARGET_LIST" | grep -c . || true)"
SEEN_TARGET_PINS=""
if [ -n "${RECONCILE_TARGETS:-}" ] && [ "$TARGET_COUNT" -eq 0 ]; then
  echo "::error::targeted reconcile requires at least one service name" >&2
  exit 2
fi
if [ "$TARGET_COUNT" -gt 0 ]; then
  if [ "$TARGET_COUNT" -gt 3 ]; then
    echo "::error::targeted reconcile accepts at most three services" >&2
    exit 2
  fi
  if [ -z "$ALLOWLIST" ]; then
    echo "::error::targeted reconcile requires the buildable-service allowlist" >&2
    exit 2
  fi
  while IFS= read -r target; do
    [ -n "$target" ] || continue
    if [[ ! "$target" =~ ^openbank-[a-z0-9-]+$ ]]; then
      echo "::error::invalid targeted reconcile service name: ${target}" >&2
      exit 2
    fi
    if grep -qxF "$target" <<< "$SEEN_TARGET_PINS"; then
      echo "::error::duplicate targeted reconcile service: ${target}" >&2
      exit 2
    fi
    if ! grep -qxF "$target" <<< "$ALLOWLIST"; then
      echo "::error::targeted reconcile service is not in the buildable allowlist: ${target}" >&2
      exit 2
    fi
    SEEN_TARGET_PINS="${SEEN_TARGET_PINS}${target}"$'\n'
  done <<< "$TARGET_LIST"
  SEEN_TARGET_PINS=""
fi
# Cap how many stranded services one tick re-drives, oldest-deployed first, so the first
# reconcile after this lands does not fan out a whole backlog (23 services today) into a
# single build fan-out + one giant gitops PR. The remainder drain on later ticks and are
# logged, never silently dropped. 0 => unlimited.
RECONCILE_MAX="${RECONCILE_MAX:-12}"

# Each entry: "<class>\t<sortkey>\t<svc>" — class 0 = own-source drift or placeholder
# (see PRIORITY above), class 1 = marker drift only; sortkey is the pinned commit's epoch
# (0 for a placeholder pin), so the oldest-deployed / never-deployed strands re-drive first.
lagging=()

# Does the service's OWN source tree carry commits the pinned image does not? This is the
# class-0 test: src/ for Gradle modules (main AND test — a provider's @State handlers live
# in src/test and the broker only learns them when that version is deployed, #11597), and
# the Python entry points for non-Gradle modules. Marker-only deltas (version.txt,
# Dockerfile, build files, shared libs) stay class 1.
own_source_drift() {
  local svc="$1" commit="$2"
  if git cat-file -e "${HEAD_SHA}:${svc}/build.gradle.kts" 2>/dev/null; then
    [ -n "$(git log --format=%H "${commit}..${HEAD_SHA}" -- "${svc}/src" 2>/dev/null | head -1)" ]
  else
    [ -n "$(git log --format=%H "${commit}..${HEAD_SHA}" -- \
              "${svc}/src" "${svc}/app.py" "${svc}/requirements.txt" 2>/dev/null | head -1)" ]
  fi
}

# Collect unique `openbank-<svc>:sandbox-<tag>` pins across every manifest.
while IFS= read -r pin; do
  [ -n "$pin" ] || continue
  svc="${pin%%:sandbox-*}"
  tag="${pin##*:sandbox-}"
  [ -n "$svc" ] && [ -n "$tag" ] || continue

  if [ "$TARGET_COUNT" -gt 0 ] && grep -qxF "$svc" <<< "$TARGET_LIST"; then
    SEEN_TARGET_PINS="${SEEN_TARGET_PINS}${svc}"$'\n'
  elif [ "$TARGET_COUNT" -gt 0 ]; then
    continue
  fi

  # Manual evidence refreshes rebuild an already-tested commit under ECR's immutable
  # tag policy, carrying a provenance-only `-run<GitHub run id>` suffix. Resolve the
  # commit part only; an arbitrary suffix remains a placeholder and is re-driven.
  if [[ "$tag" =~ ^([0-9a-f]{8,40})(-run[1-9][0-9]*)?$ ]]; then
    commit="${BASH_REMATCH[1]}"
  else
    commit=""
  fi

  # Restrict to the buildable fleet when an allowlist was supplied.
  if [ -n "$ALLOWLIST" ] && ! grep -qxF "$svc" <<< "$ALLOWLIST"; then
    continue
  fi
  case " ${RECONCILE_HOLDS:-} " in
    *" ${svc} "*)
      echo "::notice::reconcile held service ${svc} — excluded before cap; will re-offer after hold removal" >&2
      continue ;;
  esac

  # A pin that is not a resolvable commit is a placeholder (never really deployed) -> stale,
  # class 0, sortkey 0 so placeholders re-drive before any real-but-old pin.
  if [ -z "$commit" ] || ! git rev-parse -q --verify "${commit}^{commit}" >/dev/null 2>&1; then
    lagging+=("0	0	$svc")
    continue
  fi

  # Same artifact as HEAD? Exit 0 from the equivalence script means EQUIVALENT and nothing
  # else does, so a crash or an unclassifiable path lands on "lagging" — re-offering a service
  # to the unchanged gate is the cheap direction; silently never re-offering it is #11597.
  if git cat-file -e "${HEAD_SHA}:${svc}/build.gradle.kts" 2>/dev/null; then
    if bash "$EQUIV" "$svc" "$commit" "$HEAD_SHA" >/dev/null 2>&1; then
      continue
    fi
  else
    # Non-Gradle module: the push trigger's globs, including version.txt (#8127) and the
    # Python build files. Nothing else can reach that image.
    [ -n "$(git log --format=%H "${commit}..${HEAD_SHA}" -- \
              "${svc}/src/main" "${svc}/version.txt" "${svc}/Dockerfile" \
              "${svc}/app.py" "${svc}/requirements.txt" 2>/dev/null)" ] || continue
  fi
  epoch="$(git log -1 --format=%ct "${commit}^{commit}" 2>/dev/null || echo 0)"
  if own_source_drift "$svc" "$commit"; then
    lagging+=("0	${epoch}	$svc")
  else
    lagging+=("1	${epoch}	$svc")
  fi
done < <(
  # Only YAML image fields are deployed pins. Searching arbitrary text also picks up
  # historical tags in policy comments and re-drives that service every tick (#8690).
  grep -rhE '^[[:space:]]*image:[[:space:]]*[^#[:space:]]+' \
    "$GITOPS_ROOT" 2>/dev/null \
    | sed -nE 's/^[[:space:]]*image:[[:space:]]*([^#[:space:]]+).*/\1/p' \
    | grep -oE 'openbank-[a-z0-9-]+:sandbox-[A-Za-z0-9._-]+' \
    | sort -u
)

while IFS= read -r target; do
  [ -n "$target" ] || continue
  if ! grep -qxF "$target" <<< "$SEEN_TARGET_PINS"; then
    echo "::error::targeted reconcile service has no sandbox image pin in GitOps: ${target}" >&2
    exit 2
  fi
done <<< "$TARGET_LIST"

# Class first (0 before 1), then oldest-deployed, de-duplicated by service.
ranked="$(printf '%s\n' "${lagging[@]:-}" \
  | awk -F'\t' 'NF==3 && !seen[$3]++' \
  | sort -t'	' -k1,1n -k2,2n -k3,3)"
[ -n "$ranked" ] || { echo '[]'; exit 0; }

# Split the ranking by CI evidence: `ranked` keeps what the gate can pass, `late` what the search
# did not reach, the rest is dropped because the gate is certain to refuse it. See the header.
late=""
if [ "${RECONCILE_REQUIRE_CI_EVIDENCE:-false}" = "true" ] && [ "$TARGET_COUNT" -eq 0 ]; then
  asked="$(cut -f3 <<< "$ranked" | jq -R . | jq -sc .)"
  evidence_rc=0
  evidence="$(python3 "${SCRIPT_DIR}/verify-successful-service-ci.py" \
    --select-reconcile-candidates "$asked" "$HEAD_SHA")" || evidence_rc=$?
  # The lists must partition exactly what was asked; anything else is not an answer.
  if [ "$evidence_rc" -ne 0 ] || ! jq -e --argjson asked "$asked" '
      type == "object" and
      ((.proven + .unproven + .not_reached + .not_built) | sort) == ($asked | sort)
    ' >/dev/null 2>&1 <<< "$evidence"; then
    echo "::warning::reconcile could not read Services CI evidence (exit ${evidence_rc}); selecting without it, the gate still decides" >&2
  else
    jq -r '
      (.unproven[] | "::notice::reconcile skipped \(.): no finished Services CI build+contract on main at an equivalent source yet"),
      (.not_built[] | "::notice::reconcile skipped \(.): Services CI does not build it, so reconcile cannot prove it; its own push deploys it")
    ' <<< "$evidence" >&2
    rows_in() {
      awk -F'\t' 'NR==FNR { ok[$0]=1; next } ok[$3]' \
        <(jq -r --arg list "$1" '"-", .[$list][]' <<< "$evidence") <(printf '%s\n' "$ranked")
    }
    late="$(rows_in not_reached)"
    ranked="$(rows_in proven)"
    if [ -z "${ranked}${late}" ]; then
      # Behind main and nothing to offer is NOT "up to date": the caller must be able to tell
      # them apart, or a green run reads as recovery to the watch on this lane (#13587).
      echo "evidence_pending=true" >> "${RECONCILE_OUTPUT:-/dev/null}"
      echo "::warning::reconcile: $(jq length <<< "$asked") service(s) are behind main but none has Services CI evidence the gate could accept; nothing is built this tick" >&2
      echo '[]'
      exit 0
    fi
  fi
fi

# Rotating window over a list presented on stdin: prints the first `take` lines of the
# list rotated by (tick * take) mod total. With take >= total the whole list passes
# through unrotated. The rotation math mirrors the pre-class split behaviour, so a class
# whose size fits the window takes everything (no needless churn) and an oversized class
# still reaches every member within ceil(total/take) ticks.
rot_window() {
  local take="$1" tick="$2"
  local list total start
  list="$(cat)"
  total="$(printf '%s\n' "$list" | grep -c . || true)"
  [ "$total" -gt 0 ] || return 0
  if [ "$total" -le "$take" ]; then
    printf '%s\n' "$list"
    return 0
  fi
  start=$(( (tick * take) % total ))
  # Rotated position of line NR is (NR-1-start) mod total; keep the first `take`.
  # Pure awk — no head downstream, so a fast-closing reader can never SIGPIPE the
  # writers under `set -o pipefail`.
  printf '%s\n' "$list" | awk -v s="$start" -v n="$take" -v total="$total" '
    { idx = (NR - 1 - s + total) % total; if (idx < n) print }'
}

# CLASS-SPLIT FAIR CAP over the ranked rows on stdin. Class 0 (own-source drift, placeholders)
# fills the slots first — behaviour that is running nowhere outranks version-marker drift — and
# class 1 takes the remaining slots through its own rotating window. Both windows advance with
# the same tick, so an always-blocked strand cannot hold a slot forever in either class.
cap_rows() {
  local take="$1" rows code_lines marker_lines code_total code_take
  rows="$(grep -v '^$' || true)"
  if [ "$take" -le 0 ] || [ -z "$rows" ]; then return 0; fi
  if [ "$(grep -c . <<< "$rows")" -le "$take" ]; then
    printf '%s\n' "$rows"
    return 0
  fi
  code_lines="$(awk -F'\t' '$1==0' <<< "$rows")"
  marker_lines="$(awk -F'\t' '$1==1' <<< "$rows")"
  code_total="$(grep -c . <<< "$code_lines" || true)"
  code_take="$take"
  if [ "$code_total" -lt "$code_take" ]; then code_take="$code_total"; fi
  rot_window "$code_take" "$tick" <<< "$code_lines"
  if [ "$code_take" -lt "$take" ]; then
    rot_window "$(( take - code_take ))" "$tick" <<< "$marker_lines"
  fi
}

# `late` is ranked behind `ranked` and only ever gets the slots it leaves free.
all_rows="$(printf '%s\n' "$ranked" "$late" | grep -v '^$')"
selected="$all_rows"
if [ "$RECONCILE_MAX" -gt 0 ]; then
  total="$(grep -c . <<< "$all_rows")"
  if [ "$total" -gt "$RECONCILE_MAX" ]; then
    # Stateless and deterministic: the tick is the 3h schedule bucket of wall-clock time
    # (the cron cadence), overridable via RECONCILE_TICK for tests and manual re-drives.
    tick="${RECONCILE_TICK:-$(( $(date -u +%s) / 10800 ))}"
    [[ "$tick" =~ ^[0-9]+$ ]] || { echo "::error::RECONCILE_TICK '${tick}' is not a non-negative integer" >&2; exit 2; }

    selected="$(cap_rows "$RECONCILE_MAX" <<< "$ranked")"
    free=$(( RECONCILE_MAX - $(grep -c . <<< "$selected" || true) ))
    selected="$(printf '%s\n' "$selected" "$(cap_rows "$free" <<< "$late")" | grep -v '^$' || true)"
    # Log the deferred remainder to stderr — visible in the job log, never silent.
    deferred="$(printf '%s\n' "$all_rows" | grep -vxF -f <(printf '%s\n' "$selected") || true)"
    printf '%s\n' "$deferred" \
      | while IFS= read -r d; do
          [ -n "$d" ] || continue
          cls="${d%%$'\t'*}"
          svc="${d##*$'\t'}"
          echo "::notice::reconcile deferred (cap ${RECONCILE_MAX}, tick ${tick}, class ${cls}) — rotation reaches it within $(( (total + RECONCILE_MAX - 1) / RECONCILE_MAX )) ticks: ${svc}" >&2
        done
  fi
fi

printf '%s\n' "$selected" | cut -f3 | jq -R . | jq -sc 'map(select(length > 0))'
