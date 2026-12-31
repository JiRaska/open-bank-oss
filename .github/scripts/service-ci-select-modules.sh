#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Services CI scope selection: decides which Gradle modules the build matrix covers.
# Extracted verbatim from the `detect` step of .github/workflows/services-ci.yml, which sat
# exactly at the `workflow-run-step-size` limit (19000 chars) and tripped it on any one-line
# addition. Logic is unchanged; only the GitHub expression interpolations became env vars.
#
# Inputs (env):  EVENT_NAME  github.event_name
#                BASE_REF    github.base_ref (pull_request only)
#                REQUESTED_SERVICE  optional one-module workflow_dispatch selection
#                SELECT_OUT  directory to write results into
#                GITHUB_OUTPUT  (push only) receives admin-ui-pact-changed=true
# Outputs:       $SELECT_OUT/changed.txt  space-separated module list (unsorted, may be empty)
#                $SELECT_OUT/files.txt    changed-file list used for the decision
#                $SELECT_OUT/pr-base-sha.txt  refreshed base tip (PR selection only)
# Run from the repository root.
#
#   service-ci-select-modules.sh             # select
#   service-ci-select-modules.sh --self-test # prove it can select, and can fail to
set -euo pipefail

# Root-level prose and licence files: no Gradle input, read by tests only via literal path
# (README.md has one reader today), which --expand attributes. Root GRADLE files are global
# inputs and are classified before this is ever consulted.
is_root_prose_path() {
  case "$1" in
    */) return 1 ;;
    */*) return 1 ;;
    *.md|LICENSE|NOTICE|CODEOWNERS|CITATION.cff|REUSE.toml|codecov.yml|.gitignore|.gitattributes) return 0 ;;
    *) return 1 ;;
  esac
}

# These exact files are covered by Platform Images and MCP journeys. They are
# not Gradle inputs, but the normal expansion still adds any direct JVM readers.
is_mcp_harness_build_path() {
  case "$1" in
    e2e/mcp-harness/Dockerfile|e2e/mcp-harness/package.json|e2e/mcp-harness/package-lock.json) return 0 ;;
    *) return 1 ;;
  esac
}

# Preserve line boundaries without spawning grep once for every canonical module.
# Unusual names keep the original ERE semantics rather than changing their interpretation.
module_path_changed() {
  local module="$1" files="$2"
  if ! shopt -q nocasematch && [[ "$module" =~ ^openbank-[a-z0-9-]+$ ]]; then
    [[ $'\n'"$files" == *$'\n'"$module/"* ]]
  else
    grep -qE "^${module}/" <<< "$files"
  fi
}

# Replace each scripts/statements/owner-export/ path in FILES by one synthetic
# <module>/<path> line per owner declared in that directory's owners.json (the only
# ownership source), so the module fan-out and its dependency edges apply unchanged.
# ORIG_FILES keeps the real paths for literal-path reader derivation. A path the
# manifest cannot attribute (unknown, symlink, missing owner), or an edit to the mapper
# or this selector, sets OWNER_EXPORT_FULL.
owner_export_map() {
  local mapped rc
  ORIG_FILES="$FILES"
  OWNER_EXPORT_FULL=0
  mapped=$(python3 .github/scripts/owner-export-ownership.py --map <<< "$FILES") && rc=0 || rc=$?
  case "$rc" in
    0) FILES="$mapped" ;;
    3) OWNER_EXPORT_FULL=1 ;;
    *) echo "::error::owner-export ownership mapping failed (exit $rc); build scope is unknown."; return 1 ;;
  esac
  # The mapper and this selector decide what every owner-export change builds. A PR that
  # edits either must not be scoped by the code it changes, so it builds the full fleet.
  if grep -Fxq -e .github/scripts/owner-export-ownership.py \
       -e .github/scripts/service-ci-select-modules.sh <<< "$ORIG_FILES"; then
    echo "Decision: owner-export mapper or module selector changed -> full-fleet."
    OWNER_EXPORT_FULL=1
  fi
}

# Only the context build uses hosted ARM on push. Exercise its real service
# whenever the image helper changes, even alongside another scoped edit.
add_recipe_canaries() {
  if grep -Fxq '.github/scripts/service-ci-steps/prewarm-public-images.sh' <<< "$FILES" \
    || grep -Fxq '.github/testcontainers-public-images.tsv' <<< "$FILES" \
    || grep -Fxq '.github/scripts/check-testcontainers-public-images.py' <<< "$FILES"; then
    # The generic library canary never executes the hosted image pre-warm step.
    echo "Decision: hosted image pre-warm changed -> build canary openbank-statement-service."
    CHANGED="$CHANGED openbank-statement-service"
  fi
  if grep -Fxq '.github/scripts/service-ci-steps/prepare-hosted-arm-java.sh' <<< "$FILES"; then
    CHANGED="$CHANGED openbank-context-service"
  fi
}

select_modules() {
  # Canonical Gradle module list — DISCOVERED from the tree exactly like
  # settings.gradle.kts (every `openbank-*` dir with a build.gradle.kts), NOT hardcoded.
  # A hardcoded list silently drifts: a newly-added service is absent from it, so its
  # build job is skipped on the PR that introduces it AND in the nightly full-fleet run,
  # yet `all-green` passes (skipped != failed) — a branch-protection hole that let
  # openbank-fraud-service (and anacredit-service, analytics-sink) merge unbuilt (#1001).
  # Deriving it from the same rule as settings.gradle.kts keeps CI and the build in sync
  # and builds a new service on its introducing PR. `openbank-admin-ui` (Next.js) and
  # `openbank-infra` (OpenTofu) have no build.gradle.kts, so neither is picked up.
  ALL=$(for d in openbank-*/; do if [ -f "${d}build.gradle.kts" ]; then printf '%s ' "${d%/}"; fi; done)
  local requested_module valid_requested candidate_module PR_BASE_SHA="" ORIG_FILES="" OWNER_EXPORT_FULL=0
  requested_module="${REQUESTED_SERVICE:-}"
  if [ "$EVENT_NAME" = "workflow_dispatch" ] && [ -n "$requested_module" ]; then
    # A release-only push may not select this service, while deployment still needs its
    # exact build + contract proof. Reuse the same CI jobs for one operator-requested
    # module; never turn an invalid request into a full-fleet run or a Gradle argument.
    valid_requested=false
    for candidate_module in $ALL; do
      if [ "$candidate_module" = "$requested_module" ]; then
        valid_requested=true
        break
      fi
    done
    if [ "$valid_requested" != true ]; then
      echo "::error::Scoped dispatch requires exactly one existing Gradle module." >&2
      return 1
    fi
  fi

  # The sourced selector is exercised by positive and negative controls before it
  # can select a build matrix. Unknown paths still take the conservative fallback.
  # shellcheck source=.github/scripts/service-ci-pact-modules.sh
  source .github/scripts/service-ci-pact-modules.sh
  if [ "${1:-}" != fixture-preflight-passed ]; then
    pact_build_modules_self_test
    python3 .github/scripts/coverage-floor-only-diff.py --self-test
    python3 .github/scripts/owner-export-ownership.py --self-test >/dev/null
  fi

  if [ "$EVENT_NAME" = "workflow_dispatch" ] && [ -n "$requested_module" ]; then
    CHANGED="$requested_module"
    FILES=""
    echo "Decision: explicit workflow_dispatch -> verify only $requested_module."
  elif [ "$EVENT_NAME" = "schedule" ] \
     || [ "$EVENT_NAME" = "workflow_dispatch" ]; then
    echo "Event $EVENT_NAME -> build all modules (full-fleet)."
    CHANGED="$ALL"
  elif [ "$EVENT_NAME" = "push" ]; then
    # Scope service and Pact changes; release markers need fresh build/contract evidence.
    # Unknown build inputs fall back to the full fleet below. Full history makes
    # HEAD~1 available on main (squash-merged pushes are single commits).
    DIFF_BASE=HEAD~1
    # An unreadable diff is an unknown build scope, never "nothing changed": fail loud,
    # exactly like the PR lane below, instead of emitting an empty (green) matrix.
    FILES=$(git diff --no-renames --name-only "$DIFF_BASE" HEAD) \
      || { echo "::error::Cannot diff ${DIFF_BASE}..HEAD on push; build scope is unknown."; exit 1; }
    owner_export_map || return 1
    if admin_ui_pact_changed "$FILES"; then
      echo "admin-ui-pact-changed=true" >> "$GITHUB_OUTPUT"
    fi
    echo "Push changed files:"; echo "$FILES"
    # Inert = provably cannot change a compile input or a contract. A service's
    # source, any build input, Pact, or unknown automation path remains relevant and
    # therefore keeps the conservative scoped/full-fleet behavior below.
    RELEVANT=""
    while IFS= read -r f; do
      [ -z "$f" ] && continue
      # Auto deploy builds version-only releases; its exact-source Pact gate must
      # have the matching main-push build, even when application code is unchanged.
      if [[ "$f" == openbank-*/version.txt ]] && [[ " $ALL " == *" ${f%%/*} "* ]]; then
        RELEVANT="${RELEVANT}${RELEVANT:+$'\n'}${f}"
      elif ! is_inert_service_path "$f" && ! is_mcp_harness_build_path "$f"; then
        RELEVANT="${RELEVANT}${RELEVANT:+$'\n'}${f}"
      fi
    done <<< "$FILES"
    RELEVANT_COUNT=$(grep -c . <<< "$RELEVANT" || true)
    if [ "${RELEVANT_COUNT:-0}" -eq 0 ]; then
      # Inert for the fleet, but a test may still read one of these files by literal path
      # (docs-truth-agent reads README.md and docs/adr): build exactly those readers.
      CHANGED="$(python3 .github/scripts/derive-fleet-scanning-test-modules.py --expand "" --input-paths-stdin <<< "$ORIG_FILES" | tr '\n' ' ')"
      echo "Decision: push changed only inert paths (release/docs/admin-ui/infra/external workflows) -> build only their derived readers: ${CHANGED:-<none>}"
    else
      # Scope the main-push build instead of always full-fleeting (#1208/#2039). Full-fleet
      # on ANY build-relevant change is ~30 jobs and, on the 6-runner pool, wedges the queue
      # for hours (a merged contract fix sits unverified behind it — the #1348 drain, #945).
      # The safe direction is still over-build: the moment a changed path is NOT cleanly
      # attributable to a module or a pact pair, fall back to full-fleet. Never under-build
      # the Pact graph.
      #   - code-global input (core libs, gradle, build-logic) -> full-fleet.
      #     libs-lending, libs-iso20022 and libs-finance follow their declared Gradle consumers.
      #     Lib test-only paths excepted (filter-lib-test-only-paths.py).
      #   - pacts/<consumer>-<provider>.json changed -> build both Gradle modules. The
      #     Admin UI consumer is not a Gradle module: its separate trusted Pact workflow
      #     publishes it, so only its provider belongs in this matrix.
      #   - <module>/... changed -> that module.
      #   - openbank-libs/governance/ -> data for CI checks/admin-ui, not a compile input.
      #   - the CI recipe itself -> canary below.
      #   - anything else -> unattributable -> full-fleet (safety).
      FILES_CODE=$(grep -vE '^openbank-libs/governance/' <<< "$RELEVANT" || true)
      FILES_GLOBAL=$(python3 .github/scripts/filter-lib-test-only-paths.py <<< "$FILES_CODE")
      # An exact raised-floor-only diff stays local to libs-domain.
      if grep -Fxq 'openbank-libs-domain/build.gradle.kts' <<< "$FILES_GLOBAL" && python3 .github/scripts/coverage-floor-only-diff.py --base "$DIFF_BASE"; then
        echo "Decision: shared domain build script changes only its raised coverage floor."
        FILES_GLOBAL=$(grep -vFx 'openbank-libs-domain/build.gradle.kts' <<< "$FILES_GLOBAL" || true)
      fi
      if global_service_build_input_changed "$FILES_GLOBAL"; then
        echo "Decision: shared build input changed -> full-fleet."
        CHANGED="$ALL"
      else
        CHANGED=""
        SCOPE_OK=1
        while IFS= read -r f; do
          [ -z "$f" ] && continue
          case "$f" in
            pacts/*.json)
              if ! modules=$(pact_build_modules "$f"); then SCOPE_OK=0; continue; fi
              while IFS= read -r p; do
                if grep -qE "(^| )${p}( |$)" <<< " $ALL "; then CHANGED="$CHANGED $p"; else SCOPE_OK=0; fi
              done <<< "$modules" ;;
            openbank-libs/governance/*) : ;;
            # Trees no module compiles against. The tests that read files in them do so by
            # literal path, and derive-fleet-scanning-test-modules.py --expand (below) adds
            # exactly those readers, so these never need the full-fleet fallback. Measured
            # 2026-11-04: openbank-libs/governance/rules.yaml has 5 readers, a payments GitOps
            # manifest 5, a root README 1, a .github script 0 — the fallback built 86 for each.
            openbank-infra/*|openbank-contracts/*|docs/*|LICENSES/*) : ;;
            openbank-*/*)
              m="${f%%/*}"
              if grep -qE "(^| )${m}( |$)" <<< " $ALL "; then CHANGED="$CHANGED $m"; else SCOPE_OK=0; fi ;;
            *)
              if is_service_ci_recipe_path "$f" || is_root_prose_path "$f"; then :; else SCOPE_OK=0; fi ;;
          esac
        done <<< "$RELEVANT"
        if [ "$SCOPE_OK" -eq 0 ]; then
          echo "Decision: a changed path is not cleanly attributable -> full-fleet (safety)."
          CHANGED="$ALL"
        else
          # Include direct and transitive consumers of the small shared libraries.
          CHANGED="$CHANGED $(python3 .github/scripts/service-ci-library-dependents.py "$ALL" <<< "$FILES_GLOBAL")"
          # (No dedup here: the matrix JSON below is built with `sort -u`, so a service
          # named by both its src and a pact edge collapses to one job downstream.)
          # DST-harness edge (ADR-0115/#267) — same as the PR path.
          if { grep -qE '(^| )openbank-(ledger|balance|transaction|billing|interest|statement)-service( |$)' <<< " $CHANGED " \
               || grep -qE '(^| )openbank-sepa-payment( |$)' <<< " $CHANGED " \
               || grep -qE '(^| )openbank-settlement-service( |$)' <<< " $CHANGED "; } \
             && ! grep -qE '(^| )openbank-simulation( |$)' <<< " $CHANGED "; then
            CHANGED="$CHANGED openbank-simulation"
          fi
          # Generated-client edge (ADR-0319) — same as the PR path.
          if grep -qE '(^| )openbank-product-catalog( |$)' <<< " $CHANGED " \
             && ! grep -qE '(^| )openbank-client-product-catalog( |$)' <<< " $CHANGED "; then
            CHANGED="$CHANGED openbank-client-product-catalog"
          fi
          if grep -qE '(^| )openbank-transaction-service( |$)' <<< " $CHANGED " \
             && ! grep -qE '(^| )openbank-client-transaction( |$)' <<< " $CHANGED "; then
            CHANGED="$CHANGED openbank-client-transaction"
          fi
          if grep -qE '(^| )openbank-account-service( |$)' <<< " $CHANGED " \
             && ! grep -qE '(^| )openbank-client-account( |$)' <<< " $CHANGED "; then
            CHANGED="$CHANGED openbank-client-account"
          fi
          # Preserve readers of filtered cross-module fixtures on main as well as PRs.
        CHANGED="$CHANGED $(python3 .github/scripts/derive-fleet-scanning-test-modules.py \
          --expand "$CHANGED" --input-paths-stdin --filter-lib-test-only <<< "$ORIG_FILES")"
        # Exercise the affected build recipe on main as well as PRs.
          add_recipe_canaries
          if [ -z "${CHANGED// /}" ] && recipe_path_changed "$FILES"; then
            CHANGED="openbank-libs"
          fi
          echo "Decision: scoped main-push build -> ${CHANGED:-<none>}"
        fi
      fi
    fi
  else
    BASE="origin/$BASE_REF"
    # Persistent self-hosted runners REUSE the git workdir between jobs,
    # so the `origin/<base>` remote-tracking ref can be stale from an
    # earlier run. Force it to the true remote tip with an explicit
    # refspec (a bare `git fetch origin main` updates FETCH_HEAD but does
    # NOT reliably move refs/remotes/origin/main). A stale base silently
    # mis-computes the diff and under-builds changed services — a
    # branch-protection hole. Full depth (no --depth=1): a shallow graft
    # would break merge-base once main advances past this PR's base.
    git fetch --no-tags --force origin \
      "+refs/heads/$BASE_REF:refs/remotes/origin/$BASE_REF" \
      >/dev/null 2>&1 || { echo "::error::Cannot refresh ${BASE}; build scope is unknown."; exit 1; }
    PR_BASE_SHA=$(git rev-parse --verify "refs/remotes/origin/${BASE_REF}^{commit}") || { echo "::error::Cannot resolve refreshed ${BASE}; build scope is unknown."; exit 1; }
    # Compute the merge-base explicitly rather than leaning on the
    # three-dot shorthand's ref resolution, then diff from it. Equivalent
    # to BASE...HEAD but observable and robust to odd ref state.
    MB=$(git merge-base "$PR_BASE_SHA" HEAD 2>/dev/null) || { echo "::error::Cannot find merge-base with ${BASE}; build scope is unknown."; exit 1; }
    DIFF_BASE="$MB"
    FILES=$(git diff --no-renames --name-only "$MB" HEAD)
    owner_export_map || return 1
    echo "Detect: base=$BASE merge-base=$MB changed-files=$(echo "$FILES" | grep -c . || true)"
    echo "Changed files:"; echo "$FILES" | sed 's/^/  /'

    # Code-global inputs every module compiles/tests against -> rebuild all.
    # Except a lib's own test sources (filter-lib-test-only-paths.py header).
    # (openbank-libs*, version catalog, root build, gradle.properties,
    # build-logic.) A change here can alter any service's compile or test
    # inputs, so the whole fleet must rebuild.
    # NB: feed grep via a here-string, NOT `echo "$FILES" | grep -q`: under
    # pipefail the SIGPIPE (141) racily reads a match as FALSE and drops modules.
    # Governance catalogs (openbank-libs/governance/) are data for CI
    # checks + admin-ui, not a compile/test input of any module — an
    # ADR/control-catalog edit must not cost a 28-module fleet run.
    #
    # `openbank-libs/` alone is stale since ADR-0122 split the module in two
    # (#33/#34): openbank-libs-domain and openbank-libs-runtime are compiled
    # into EVERY service exactly like openbank-libs was, and
    # openbank-libs-testing supplies the shared Pact/authz/outbox conformance
    # kits every service's test source set depends on (testImplementation) —
    # i.e. it can change *how* a provider's Pact verification test runs
    # without touching that provider's own src/ or any pacts/*.json, and
    # without a `pacts/` diff to catch it downstream (issue #1208 triage,
    # gap #2). A literal `^openbank-libs/` prefix does not match any of the
    # three split module names, so before this fix a change to any of them
    # fell through to the per-module fan-out below and rebuilt only that
    # module itself — a silent under-build of every other service's compile
    # and Pact-provider-test inputs. auto-deploy.yml's analogous SHARED_CHANGED
    # check already lists openbank-libs-domain/openbank-libs-runtime
    # explicitly (#376); this brings services-ci.yml's PR-path trigger in
    # line with it, plus openbank-libs-testing (auto-deploy correctly omits
    # it — it's test-only, never shipped in a runtime image).
    # Release PRs keep their existing scope: bookkeeping does not change contracts.
    # The main-push lane above builds version markers once they land, because auto
    # deploy requires exact-source build/contract provenance for the released image.
    FILES_CODE=$(grep -vE '^openbank-libs/governance/|^openbank-libs/docs/[^/]+\.md$|(/version\.txt$)|(/CHANGELOG\.md$)|(^\.release-please-manifest\.json$)|(^release-please-config\.json$)' <<< "$FILES" || true)
    FILES_GLOBAL=$(python3 .github/scripts/filter-lib-test-only-paths.py <<< "$FILES_CODE")
    # Match the push selector: an exact raised-floor-only diff stays local.
    if grep -Fxq 'openbank-libs-domain/build.gradle.kts' <<< "$FILES_GLOBAL" && python3 .github/scripts/coverage-floor-only-diff.py --base "$DIFF_BASE"; then
      echo "Decision: shared domain build script changes only its raised coverage floor."
      FILES_GLOBAL=$(grep -vFx 'openbank-libs-domain/build.gradle.kts' <<< "$FILES_GLOBAL" || true)
    fi
    # gradle/verification-metadata.xml is checked by the `verification-metadata` shard jobs,
    # which regenerate it for EVERY Gradle module (derive-verification-modules.py treats it as
    # a shared input) with --refresh-dependencies and fail on a missing entry or a Gradle error
    # (malformed XML). A module build adds nothing for this file alone: verification is
    # `lenient` (gradle.properties), so a wrong checksum is a warning there, never a failure.
    # all-green requires the shards' success whenever they were selected. PR path only: the
    # main push keeps its full-fleet build. Any other global input still widens below.
    if grep -Fxq 'gradle/verification-metadata.xml' <<< "$FILES_GLOBAL"; then
      echo "Decision: gradle/verification-metadata.xml -> verification-metadata shards, not module builds."
      FILES_GLOBAL=$(grep -vFx 'gradle/verification-metadata.xml' <<< "$FILES_GLOBAL" || true)
    fi
    if global_service_build_input_changed "$FILES_GLOBAL"; then
      echo "Decision: shared build input changed -> build all modules."
      CHANGED="$ALL"
    else
      echo "Decision: per-module fan-out (no code-global change)."
      CHANGED=""
      for m in $ALL; do
        if module_path_changed "$m" "$FILES_CODE"; then
          CHANGED="$CHANGED $m"
        fi
      done
      CHANGED="$CHANGED $(python3 .github/scripts/service-ci-library-dependents.py "$ALL" <<< "$FILES_GLOBAL")"
      # A changed pact builds BOTH sides, exactly as the main-push path above already
      # does. Without this the PR path attributes files ONLY by `^<module>/`, so a
      # pact-only PR matched no module, built nothing, and merged green — then broke the
      # PROVIDER's build on main, where nobody is watching a service they did not touch.
      # That is #8697: three consumer pacts gained a "no valid M2M identity is presented"
      # interaction, transaction-service had no such provider state, and main went red
      # with the causing PR long merged (issue #8984).
      # Derivation matches the push path (split on the LAST '-openbank-'). A consumer that
      # is not a Gradle module is skipped rather than failing the scoping: openbank-admin-ui
      # authors five of the committed pacts and builds in its own workflow. A PROVIDER that
      # does not resolve to a module is not skippable — it is the side that verifies — so
      # that falls back to the full fleet, the safe direction this detector always takes.
      while IFS= read -r f; do
        [ -z "$f" ] && continue
        base=$(basename "$f" .json)
        case "$base" in
          *-openbank-*) ;;
          *) echo "Pact ${f} does not carry a '<consumer>-openbank-<provider>' name -> full-fleet."
             CHANGED="$ALL"; break ;;
        esac
        prov="openbank-${base##*-openbank-}"
        cons="${base%-openbank-*}"
        if ! grep -qE "(^| )${prov}( |\$)" <<< " $ALL "; then
          echo "Pact ${f} names provider ${prov}, which is not a module -> full-fleet."
          CHANGED="$ALL"; break
        fi
        CHANGED="$CHANGED $prov"
        if grep -qE "(^| )${cons}( |\$)" <<< " $ALL "; then CHANGED="$CHANGED $cons"; fi
      done <<< "$(grep -E '^pacts/.*\.json$' <<< "$FILES_CODE" || true)"
      # DST harness dependency edge (ADR-0115). openbank-simulation validates money-path
      # invariants against the ledger/balance/transaction domains, but this detector is
      # per-directory, NOT dependency-aware: a change to one of those services would build
      # only that service and silently skip the simulation that depends on it. Add the edge
      # explicitly so the invariant checker runs on every money-path change (it already runs
      # on its own edits, on push to main, and nightly). Code-global changes (libs etc.)
      # already build everything incl. the simulation, so this only matters per-module.
      # Issue #267 (ADR-0100 full-service adoption) extended the same project-dependency
      # binding to sepa-payment (directory openbank-sepa-payment, no "-service" suffix)
      # and settlement-service. Billing, interest and statement are also imported into
      # the DST runner: without these edges their domain changes could ship without
      # running the invariant/fault sweep that exercises them.
      if { grep -qE '(^| )openbank-(ledger|balance|transaction|billing|interest|statement)-service( |$)' <<< " $CHANGED " \
           || grep -qE '(^| )openbank-sepa-payment( |$)' <<< " $CHANGED " \
           || grep -qE '(^| )openbank-settlement-service( |$)' <<< " $CHANGED "; } \
         && ! grep -qE '(^| )openbank-simulation( |$)' <<< " $CHANGED "; then
        echo "Decision: money-path change -> add openbank-simulation (DST harness, ADR-0115/#267)."
        CHANGED="$CHANGED openbank-simulation"
      fi
      # Generated-client edge (ADR-0319): the client's input is the provider's openapi.yaml.
      if grep -qE '(^| )openbank-product-catalog( |$)' <<< " $CHANGED " \
         && ! grep -qE '(^| )openbank-client-product-catalog( |$)' <<< " $CHANGED "; then
        CHANGED="$CHANGED openbank-client-product-catalog"
      fi
      if grep -qE '(^| )openbank-transaction-service( |$)' <<< " $CHANGED " \
         && ! grep -qE '(^| )openbank-client-transaction( |$)' <<< " $CHANGED "; then
        CHANGED="$CHANGED openbank-client-transaction"
      fi
      if grep -qE '(^| )openbank-account-service( |$)' <<< " $CHANGED " \
         && ! grep -qE '(^| )openbank-client-account( |$)' <<< " $CHANGED "; then
        CHANGED="$CHANGED openbank-client-account"
      fi
      # Tests reading OTHER modules' trees escape the fan-out above (#10010 -> #11513).
      # Derived from test sources; rationale in the script header.
      CHANGED="$CHANGED $(python3 .github/scripts/derive-fleet-scanning-test-modules.py \
        --expand "$CHANGED" --input-paths-stdin --filter-lib-test-only <<< "$ORIG_FILES")"
      # A change to the CI recipe itself (services-ci / _service-ci) can NOT
      # alter any service's compile/test inputs, so it does NOT warrant a
      # 28-module fan-out -- that is what turned the trivial #547 cache-flag
      # flip into a flaky full-fleet run. The recipe still needs validating
      # end-to-end. Use a specific canary when needed, otherwise openbank-libs runs the same job
      # template -- checkout, toolchain, setup-gradle and :build (each service's
      # tests boot their own Testcontainers, #578; there is no shared infra boot
      # step left to exercise) -- exercising the entire recipe on a single job.
      # Skip the generic canary if a service is already in the matrix (it validates
      # the recipe too).
      add_recipe_canaries
      if [ -z "${CHANGED// /}" ] && recipe_path_changed "$FILES"; then
        echo "Decision: recipe-only change -> build canary openbank-libs."
        CHANGED="openbank-libs"
      fi
    fi
  fi

  # PRs must retain the same conservative unknown-path fallback as main.
  if [ "$EVENT_NAME" = "pull_request" ]; then
    while IFS= read -r f; do
      [ -z "$f" ] && continue
      { is_inert_service_path "$f" || is_mcp_harness_build_path "$f"; } && continue
      # pull_request only: the main push keeps its full-fleet run so every deployed SHA has
      # a green Services CI of its own.
      if gitops_image_pin_only_change "$f" "$DIFF_BASE"; then
        echo "Decision: $f changes only container image pins -> inert."
        continue
      fi
      case "$f" in
        openbank-libs/governance/*|pacts/*.json) continue ;;
        # Verified by the verification-metadata shards (see the global-input check above).
        gradle/verification-metadata.xml) continue ;;
        # Helm pin integrity and values are validated independently in GitOps CI.
        # Keep every literal reader and all other unknown/global inputs in scope.
        ci/artifacts.lock)
          if python3 -I .github/scripts/check-artifact-lock.py --helm-updates-only "$DIFF_BASE"; then
            echo "Decision: artifact lock updates only existing Helm pins."
            continue
          fi ;;
        # Same owned trees as the push path: readers are derived, never the full fleet.
        openbank-infra/*|openbank-contracts/*|docs/*|LICENSES/*) continue ;;
        openbank-*/*)
          m="${f%%/*}"
          if grep -qE "(^| )${m}( |$)" <<< " $ALL "; then continue; fi ;;
      esac
      if is_service_ci_recipe_path "$f" || is_root_prose_path "$f"; then continue; fi
      CHANGED="$ALL"
      echo "Decision: unowned PR input ($f) -> full-fleet."
      break
    done <<< "$FILES"
  fi

  if [ "${OWNER_EXPORT_FULL:-0}" = 1 ]; then
    echo "Decision: owner-export path not attributable by owners.json -> full-fleet."
    CHANGED="$ALL"
  fi
  mkdir -p "$SELECT_OUT"
  printf '%s' "$CHANGED" > "$SELECT_OUT/changed.txt"
  printf '%s' "${ORIG_FILES:-${FILES:-}}" > "$SELECT_OUT/files.txt"
  if [ -n "${PR_BASE_SHA:-}" ]; then
    printf '%s\n' "$PR_BASE_SHA" > "$SELECT_OUT/pr-base-sha.txt"
  fi
}

self_test() {
  local root repo out rc=0
  # The common path must not call grep, and must match a whole module at a line start.
  if ! (
    grep() { return 99; }
    module_path_changed openbank-a-service $'other/file\nopenbank-a-service/src/A.kt' &&
      module_path_changed openbank-a-service 'openbank-a-service/src/A.kt' &&
      ! module_path_changed openbank-a-service 'other/openbank-a-service/src/A.kt' &&
      ! module_path_changed openbank-a-service 'openbank-a-service-other/src/A.kt' &&
      ! module_path_changed openbank-a-service ''
  ); then
    echo 'SELF-TEST FAIL: canonical module matching changed or spawned grep'
    return 1
  fi
  if ! module_path_changed 'openbank-a.service' 'openbank-aXservice/src/A.kt'; then
    echo 'SELF-TEST FAIL: noncanonical module lost its existing ERE semantics'
    return 1
  fi
  if ! (
    shopt -s nocasematch
    ! module_path_changed openbank-a-service 'OPENBANK-A-SERVICE/src/A.kt'
  ); then
    echo 'SELF-TEST FAIL: inherited nocasematch changed grep case semantics'
    return 1
  fi
  root=$(git rev-parse --show-toplevel)
  repo=$(mktemp -d)
  out=$(mktemp -d)
  trap 'rm -rf "$repo" "$out"' RETURN
  # The sandbox must not inherit the OUTER repo's git state. The gate runner exports
  # GIT_INDEX_FILE (a private copy of the real index) and CI may carry global config such as
  # commit.gpgsign, hooks or a default branch, any of which made a sandbox git command fail
  # while the old `>/dev/null 2>&1` hid it: the later `git checkout main && ... commit` chain
  # then short-circuited, HEAD~1..HEAD stayed on the shared-build-input commit, and the
  # "inert push builds nothing" case read the full fleet with no error shown.
  local gitenv=(env -u GIT_INDEX_FILE -u GIT_DIR -u GIT_WORK_TREE -u GIT_OBJECT_DIRECTORY
    -u GIT_ALTERNATE_OBJECT_DIRECTORIES -u GIT_COMMON_DIR -u GIT_PREFIX
    GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1)
  sg() { ( cd "$repo" && "${gitenv[@]}" git -c commit.gpgsign=false -c core.hooksPath=/dev/null "$@" ); }
  setup_fail() { echo "SELF-TEST FAIL: sandbox setup step failed: $*"; cat "$out/setup.log" 2>/dev/null; return 1; }
  sg_do() { sg "$@" >>"$out/setup.log" 2>&1 || { setup_fail "git $*"; return 1; }; }
  (
    sg_do init -q -b main . &&
    sg_do config user.email t@example.invalid && sg_do config user.name t
  ) || return 1
  mkdir -p "$repo/.github/scripts" "$repo/openbank-a-service/src" "$repo/openbank-b-service/src" "$repo/docs" \
           "$repo/openbank-c-service/src/test/kotlin"
  # Keep the fixture repository small while running the real selector helpers.
  (cd "$root/.github/scripts" && cp check-artifact-lock.py coverage-floor-only-diff.py derive-fleet-scanning-test-modules.py \
    filter-lib-test-only-paths.py gitops-image-pin-only.py library_dependency_graph.py \
    runtime_resource_inputs.py service-ci-library-dependents.py service-ci-pact-modules.sh \
    owner-export-ownership.py \
    "$repo/.github/scripts/") || return 1
  : > "$repo/openbank-a-service/build.gradle.kts"; : > "$repo/openbank-b-service/build.gradle.kts"
  : > "$repo/openbank-a-service/src/A.kt"; : > "$repo/openbank-b-service/src/B.kt"; : > "$repo/docs/x.md"
  : > "$repo/openbank-c-service/build.gradle.kts"
  # A test that reads every sibling module (fleet scanner) must ride along with any change.
  printf '%s\n' 'val r = File("..").listFiles()!!.filter { it.name.startsWith("openbank-") }' > "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  mkdir -p "$repo/gradle"; : > "$repo/gradle/verification-metadata.xml"; : > "$repo/gradle/libs.versions.toml"
  : > "$repo/.gitleaks.toml"; : > "$repo/.dockerignore"
  mkdir -p "$repo/ci"
  cat > "$repo/ci/artifacts.lock" <<'LOCK'
{"schema":1,"artifacts":[{"name":"helm-chart/example","kind":"helm-chart","version":"1.0.0","repo":"https://example.invalid/","platforms":{"any":{"url":"https://example.invalid/chart.tgz","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}},{"name":"gradle-distribution","kind":"binary-archive","version":"9.9.4","platforms":{"any":{"url":"https://example.invalid/gradle.zip","sha256":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}}]}
LOCK

  # The owner-export manifest lives on the base: a branch that edits it is unattributable.
  mkdir -p "$repo/scripts/statements/owner-export"
  printf '%s\n' '{"consumers": ["openbank-a-service"], "paths": {"README.md": {"producers": []},' \
    '"statement-registry.sql": {"producers": ["openbank-a-service"]}, "unowned.sql": {}}}' \
    > "$repo/scripts/statements/owner-export/owners.json"
  sg_do add -A && sg_do commit -q -m base &&
  sg_do remote add origin "$repo" && sg_do fetch -q origin main &&
  sg_do checkout -q -b pr || return 1
  # Every case uses the same helpers. Prove them once in the hermetic fixture;
  # ordinary entry points still run their full preflight before emitting a matrix.
  ( cd "$repo" && "${gitenv[@]}" bash -e -c '
      source .github/scripts/service-ci-pact-modules.sh
      pact_build_modules_self_test
      python3 .github/scripts/coverage-floor-only-diff.py --self-test
      python3 .github/scripts/owner-export-ownership.py --self-test >/dev/null
    ' ) || return 1
  local base_sha; base_sha=$(sg rev-parse HEAD)
  echo a >> "$repo/openbank-a-service/src/A.kt"
  sg_do commit -q -am a || return 1
  expect() { # name want got
    if [ "$2" != "$3" ]; then echo "SELF-TEST FAIL: $1: want '$2' got '$3'"; rc=1; else echo "ok: $1 -> '$3'"; fi
  }
  fixture_select() { # event [requested-service]
    (
      cd "$repo" && rm -f "$out/changed.txt" &&
        "${gitenv[@]}" EVENT_NAME="$1" REQUESTED_SERVICE="${2:-}" BASE_REF=main \
          SELECT_OUT="$out" GITHUB_OUTPUT="$out/gho" \
          bash -c 'source "$1"; select_modules fixture-preflight-passed' \
          _ "$root/.github/scripts/service-ci-select-modules.sh" >"$out/log" 2>&1
    )
  }
  run() { # event [requested-service]; prints sorted module list
    fixture_select "$@" || { echo "SELF-TEST FAIL: run $1 exited non-zero"; cat "$out/log"; rc=1; }
    tr ' ' '\n' < "$out/changed.txt" | grep -v '^$' | sort -u | tr '\n' ' ' || true
  }
  reject_dispatch() {
    if fixture_select workflow_dispatch "$2"; then
      echo "SELF-TEST FAIL: $1 accepted an invalid bounded selection"
      rc=1
    elif [ -e "$out/changed.txt" ]; then
      echo "SELF-TEST FAIL: $1 emitted a build matrix after rejection"
      rc=1
    else
      echo "ok: $1 rejected without a build matrix"
    fi
  }
  expect schedule-builds-all-and-ignores-manual-selector "openbank-a-service openbank-b-service openbank-c-service " "$(run schedule openbank-b-service)"
  expect default-dispatch-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run workflow_dispatch)"
  expect bounded-dispatch-builds-only-requested-module "openbank-b-service " "$(run workflow_dispatch openbank-b-service)"
  reject_dispatch unknown-module openbank-missing-service
  reject_dispatch multiple-modules 'openbank-a-service openbank-b-service'
  reject_dispatch path-traversal '../openbank-a-service'
  reject_dispatch multiline $'openbank-a-service\nopenbank-b-service'
  reject_dispatch shell-syntax 'openbank-a-service;true'
  expect pr-scopes-to-changed-module-plus-fleet-scanner "openbank-a-service openbank-c-service " "$(run pull_request)"
  # Negative control: a shared build input must widen to the full fleet, not stay scoped.
  echo x > "$repo/build.gradle.kts"
  sg_do add build.gradle.kts && sg_do commit -q -m g || return 1
  expect pr-global-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  # Push of only an inert path (docs) builds nothing.
  sg_do checkout -q main || return 1
  echo d >> "$repo/docs/x.md"
  sg_do commit -q -am d || return 1
  expect push-inert-builds-nothing "" "$(run push)"
  # A release-only main push still needs its own published build/contract proof.
  echo 1.1.0 > "$repo/openbank-a-service/version.txt"
  sg_do add openbank-a-service/version.txt && sg_do commit -q -m release || return 1
  expect push-release-builds-released-module-plus-scanner "openbank-a-service openbank-c-service " "$(run push)"
  echo changelog > "$repo/openbank-b-service/CHANGELOG.md"
  sg_do add openbank-b-service/CHANGELOG.md && sg_do commit -q -m changelog || return 1
  expect push-changelog-builds-only-derived-reader "openbank-c-service " "$(run push)"
  # Tool-only config: inert alone, never masking a module change beside it.
  pr_from_base() { # branch; then edits; commits all tracked changes
    sg_do checkout -q -b "$1" "$base_sha"
  }
  pr_from_base pr-gitleaks || return 1
  echo x >> "$repo/.gitleaks.toml"; sg_do commit -q -am gl || return 1
  expect pr-gitleaks-only-builds-nothing "" "$(run pull_request)"
  echo b >> "$repo/openbank-a-service/src/A.kt"; sg_do commit -q -am glm || return 1
  expect pr-gitleaks-plus-module-builds-that-module "openbank-a-service openbank-c-service " "$(run pull_request)"
  pr_from_base pr-assistant-plugin || return 1
  mkdir -p "$repo/integrations/assistant-plugins"
  echo '{}' > "$repo/integrations/assistant-plugins/listing.json"
  sg_do add integrations/assistant-plugins/listing.json && sg_do commit -q -m assistant-plugin || return 1
  expect pr-assistant-plugin-only-builds-nothing "" "$(run pull_request)"
  expect push-assistant-plugin-only-builds-nothing "" "$(run push)"
  printf '%s\n' 'val listing = java.io.File("../integrations/assistant-plugins/listing.json")' >> "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  expect pr-assistant-plugin-selects-direct-reader "openbank-c-service " "$(run pull_request)"
  sg_do restore openbank-c-service/src/test/kotlin/Scan.kt || return 1
  echo x > "$repo/integrations/assistant-plugins/build.gradle.kts"
  sg_do add integrations/assistant-plugins/build.gradle.kts && sg_do commit -q -m unknown-plugin-input || return 1
  expect pr-unknown-assistant-plugin-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-unknown-assistant-plugin-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-mcp-harness || return 1
  mkdir -p "$repo/e2e/mcp-harness"
  for f in Dockerfile package.json package-lock.json; do
    echo x > "$repo/e2e/mcp-harness/$f"
  done
  sg_do add e2e/mcp-harness/{Dockerfile,package.json,package-lock.json} &&
    sg_do commit -q -m mcp-harness || return 1
  expect pr-mcp-harness-builds-no-gradle-module "" "$(run pull_request)"
  expect push-mcp-harness-builds-no-gradle-module "" "$(run push)"
  printf '%s\n' 'val harness = java.io.File("../e2e/mcp-harness/package-lock.json")' >> "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  expect pr-mcp-harness-selects-direct-reader "openbank-c-service " "$(run pull_request)"
  expect push-mcp-harness-selects-direct-reader "openbank-c-service " "$(run push)"
  sg_do restore openbank-c-service/src/test/kotlin/Scan.kt || return 1
  echo x > "$repo/e2e/mcp-harness/example.unknown"
  sg_do add e2e/mcp-harness/example.unknown && sg_do commit -q -m unknown-harness-input || return 1
  expect pr-unknown-mcp-harness-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-unknown-mcp-harness-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-benchmark-tooling || return 1
  mkdir -p "$repo/perf/"{profiles,scripts,tests}
  printf '%s\n' '# Soak schedule' > "$repo/perf/profiles/soak.md"
  printf '%s\n' 'print("schedule")' > "$repo/perf/scripts/soak.py"
  printf '%s\n' 'import unittest' > "$repo/perf/tests/test_soak.py"
  sg_do add perf/profiles/soak.md perf/scripts/soak.py perf/tests/test_soak.py &&
    sg_do commit -q -m benchmark-tooling || return 1
  expect pr-benchmark-tooling-no-jvm-reader "" "$(run pull_request)"
  expect push-benchmark-tooling-no-jvm-reader "" "$(run push)"
  printf '%s\n' 'val fixture = File("../perf/profiles/soak.md").readText()' >> "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  printf '%s\n' 'tasks.named("processResources") { from(rootProject.file(".")) { include("perf/scripts/*.py") } }' > "$repo/openbank-b-service/build.gradle.kts"
  expect pr-benchmark-tooling-preserves-jvm-readers "openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-benchmark-tooling-preserves-jvm-readers "openbank-b-service openbank-c-service " "$(run push)"
  printf '%s\n' 'tasks.named("processResources") { from(rootProject.file(dynamicPath)) }' > "$repo/openbank-b-service/build.gradle.kts"
  local benchmark_event
  for benchmark_event in pull_request push; do
    if fixture_select "$benchmark_event" || [ -e "$out/changed.txt" ]; then
      echo "SELF-TEST FAIL: unreadable benchmark resource scope emitted a $benchmark_event matrix"
      rc=1
    else
      echo "ok: unreadable benchmark resource scope rejected on $benchmark_event"
    fi
  done
  sg_do restore openbank-b-service/build.gradle.kts openbank-c-service/src/test/kotlin/Scan.kt || return 1
  echo 'profile: unknown' > "$repo/perf/profiles/nested.yaml"
  sg_do add perf/profiles/nested.yaml && sg_do commit -q -m unknown-benchmark-input || return 1
  expect pr-unknown-benchmark-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-unknown-benchmark-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-owned-transaction-read-perf || return 1
  mkdir -p "$repo/perf/k6" "$repo/perf/profiles"
  for f in perf/k6/owned-transaction-read.js perf/k6/owned-transaction-read.test.cjs \
    perf/profiles/adr-0356-owned-transaction-read.md; do
    echo x > "$repo/$f"
    sg_do add "$f" || return 1
  done
  sg_do commit -q -m owned-transaction-read-perf || return 1
  expect pr-owned-transaction-read-perf-builds-no-gradle-module "" "$(run pull_request)"
  expect push-owned-transaction-read-perf-builds-no-gradle-module "" "$(run push)"
  printf '%s\n' 'val perf = java.io.File("../perf/k6/owned-transaction-read.js")' >> "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  expect pr-owned-transaction-read-perf-selects-direct-reader "openbank-c-service " "$(run pull_request)"
  expect push-owned-transaction-read-perf-selects-direct-reader "openbank-c-service " "$(run push)"
  sg_do restore openbank-c-service/src/test/kotlin/Scan.kt || return 1
  echo x > "$repo/perf/k6/unknown.cjs"
  sg_do add perf/k6/unknown.cjs && sg_do commit -q -m unknown-perf-input || return 1
  expect pr-unknown-perf-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-unknown-perf-input-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-historical-statement-tools || return 1
  printf '%s\n' '# Standalone planner' > "$repo/scripts/statements/historical_backfill_plan.py"
  sg_do add scripts/statements/historical_backfill_plan.py && sg_do commit -q -m historical-tools || return 1
  expect pr-historical-tools-no-jvm-reader "" "$(run pull_request)"
  expect push-historical-tools-no-jvm-reader "" "$(run push)"
  printf '%s\n' 'val fixture = File("../scripts/statements/historical_backfill_plan.py").readText()' >> "$repo/openbank-c-service/src/test/kotlin/Scan.kt"
  expect pr-historical-tools-preserve-readers "openbank-c-service " "$(run pull_request)"
  expect push-historical-tools-preserve-readers "openbank-c-service " "$(run push)"
  sg_do restore openbank-c-service/src/test/kotlin/Scan.kt || return 1
  rm "$repo/scripts/statements/historical_backfill_plan.py"
  ln -s owner-export/owners.json "$repo/scripts/statements/historical_backfill_plan.py"
  sg_do add scripts/statements/historical_backfill_plan.py && sg_do commit -q -m historical-tool-symlink || return 1
  expect pr-historical-tool-symlink-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-historical-tool-symlink-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  # Owner-export: owners.json is the only ownership source. An owned SQL file builds only its
  # owner, never the fleet; prose builds only its literal readers.
  pr_from_base pr-owner-export-sql || return 1
  printf '%s\n' 'SELECT 1;' > "$repo/scripts/statements/owner-export/statement-registry.sql"
  sg_do add scripts/statements/owner-export/statement-registry.sql && sg_do commit -q -m owner-sql || return 1
  expect pr-owner-export-sql-builds-its-owner "openbank-a-service " "$(run pull_request)"
  expect push-owner-export-sql-builds-its-owner "openbank-a-service " "$(run push)"
  pr_from_base pr-owner-export-prose || return 1
  echo x > "$repo/scripts/statements/owner-export/README.md"
  sg_do add scripts/statements/owner-export/README.md && sg_do commit -q -m owner-prose || return 1
  expect pr-owner-export-prose-builds-nothing "" "$(run pull_request)"
  expect push-owner-export-prose-builds-nothing "" "$(run push)"
  printf '%s\n' 'tasks.named("processResources") { from(rootProject.file(".")) { include("scripts/statements/owner-export/*.md") } }' > "$repo/openbank-b-service/build.gradle.kts"
  expect pr-owner-export-prose-preserves-original-path-readers "openbank-b-service " "$(run pull_request)"
  expect push-owner-export-prose-preserves-original-path-readers "openbank-b-service " "$(run push)"
  sg_do restore openbank-b-service/build.gradle.kts || return 1
  pr_from_base pr-unknown-owner-export || return 1
  printf '%s\n' 'SELECT 1;' > "$repo/scripts/statements/owner-export/unknown.sql"
  sg_do add scripts/statements/owner-export/unknown.sql && sg_do commit -q -m unknown-owner-export || return 1
  expect pr-unknown-owner-export-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-unknown-owner-export-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-owner-export-missing-owner || return 1
  printf '%s\n' 'SELECT 1;' > "$repo/scripts/statements/owner-export/unowned.sql"
  sg_do add scripts/statements/owner-export/unowned.sql && sg_do commit -q -m missing-owner || return 1
  expect pr-owner-export-missing-owner-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-owner-export-missing-owner-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-owner-export-symlink || return 1
  ln -s ../../../docs/x.md "$repo/scripts/statements/owner-export/statement-registry.sql"
  sg_do add scripts/statements/owner-export/statement-registry.sql && sg_do commit -q -m owner-symlink || return 1
  expect pr-owner-export-symlink-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-owner-export-symlink-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  pr_from_base pr-owner-export-mixed || return 1
  printf '%s\n' 'SELECT 1;' > "$repo/scripts/statements/owner-export/statement-registry.sql"
  echo x > "$repo/scripts/statements/owner-export/test_new.py"
  sg_do add scripts/statements/owner-export && sg_do commit -q -m owner-mixed || return 1
  expect pr-owner-export-mixed-with-unknown-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-owner-export-mixed-with-unknown-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  # A push whose diff cannot be computed (no HEAD~1 here) must fail loud, never emit an
  # empty matrix: an empty FILES list reads as "nothing changed" and the push goes green.
  sg_do checkout -q --orphan push-no-parent && sg_do commit -q -m root || return 1
  if fixture_select push; then
    echo "SELF-TEST FAIL: push-unreadable-diff-fails-loud exited zero"; rc=1
  elif [ -e "$out/changed.txt" ]; then
    echo "SELF-TEST FAIL: push-unreadable-diff-fails-loud emitted a build matrix"; rc=1
  else
    echo "ok: push-unreadable-diff-fails-loud rejected without a build matrix"
  fi
  # The ownership mapper decides what owner-export changes build, so an edit to it must not
  # be scoped by itself: it builds the full fleet on both events.
  pr_from_base pr-owner-export-mapper || return 1
  echo '# edit' >> "$repo/.github/scripts/owner-export-ownership.py"
  sg_do commit -q -am mapper || return 1
  expect pr-owner-export-mapper-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  expect push-owner-export-mapper-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  # Negative control: .dockerignore is an image input and stays full-fleet.
  pr_from_base pr-dockerignore || return 1
  echo x >> "$repo/.dockerignore"; sg_do commit -q -am di || return 1
  expect pr-dockerignore-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  # Verification metadata alone goes to the metadata shards, not the module builds...
  pr_from_base pr-vmeta || return 1
  echo x >> "$repo/gradle/verification-metadata.xml"; sg_do commit -q -am vm || return 1
  expect pr-verification-metadata-only-builds-no-module "" "$(run pull_request)"
  # ...but beside any other global input it still widens to the fleet.
  echo x >> "$repo/gradle/libs.versions.toml"; sg_do commit -q -am vml || return 1
  expect pr-verification-metadata-plus-catalog-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  # A JVM test that reads the inert file by literal path is still built.
  sg_do checkout -q main || return 1
  mkdir -p "$repo/openbank-b-service/src/test/kotlin"
  printf '%s\n' 'val rules = File("../.gitleaks.toml").readText()' > "$repo/openbank-b-service/src/test/kotlin/R.kt"
  sg_do add openbank-b-service/src/test/kotlin/R.kt && sg_do commit -q -m reader || return 1
  sg_do fetch -q origin main && sg_do checkout -q -b pr-reader || return 1
  echo y >> "$repo/.gitleaks.toml"; sg_do commit -q -am glr || return 1
  expect pr-gitleaks-builds-its-literal-path-reader "openbank-b-service " "$(run pull_request)"
  expect push-gitleaks-builds-its-literal-path-reader "openbank-b-service " "$(run push)"
  pr_from_base pr-helm-lock || return 1
  python3 -c 'from pathlib import Path; p=Path("'$repo'/ci/artifacts.lock"); p.write_text(p.read_text().replace("1.0.0", "2.0.0"))' || return 1
  sg_do commit -q -am helm-update || return 1
  expect pr-helm-lock-builds-no-gradle-module "" "$(run pull_request)"
  expect push-helm-lock-keeps-fleet "openbank-a-service openbank-b-service openbank-c-service " "$(run push)"
  echo x >> "$repo/openbank-a-service/src/A.kt"; sg_do commit -q -am mixed-source || return 1
  expect pr-helm-lock-and-source-builds-source "openbank-a-service openbank-c-service " "$(run pull_request)"
  python3 -c 'from pathlib import Path; p=Path("'$repo'/ci/artifacts.lock"); p.write_text(p.read_text().replace("9.9.4", "9.9.5"))' || return 1
  sg_do commit -q -am mixed-lock || return 1
  expect pr-mixed-helm-and-gradle-lock-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  pr_from_base pr-malformed-helm-lock || return 1
  echo invalid > "$repo/ci/artifacts.lock"; sg_do commit -q -am malformed || return 1
  expect pr-malformed-lock-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  pr_from_base pr-helm-lock-unknown-path || return 1
  python3 -c 'from pathlib import Path; p=Path("'$repo'/ci/artifacts.lock"); p.write_text(p.read_text().replace("1.0.0", "2.0.0"))' || return 1
  echo x > "$repo/unknown-input"; sg_do add unknown-input && sg_do commit -q -am unknown-input || return 1
  expect pr-helm-lock-and-unknown-builds-all "openbank-a-service openbank-b-service openbank-c-service " "$(run pull_request)"
  sg_do checkout -q main || return 1
  printf '%s\n' 'val lock = File("../ci/artifacts.lock").readText()' > "$repo/openbank-b-service/src/test/kotlin/Lock.kt"
  sg_do add openbank-b-service/src/test/kotlin/Lock.kt && sg_do commit -q -m lock-reader || return 1
  sg_do fetch -q origin main && sg_do checkout -q -b pr-helm-lock-reader || return 1
  python3 -c 'from pathlib import Path; p=Path("'$repo'/ci/artifacts.lock"); p.write_text(p.read_text().replace("1.0.0", "2.0.0"))' || return 1
  sg_do commit -q -am helm-update || return 1
  expect pr-helm-lock-preserves-literal-reader "openbank-b-service " "$(run pull_request)"
  echo "SUBJECTS=75  # scenarios exercised"
  return $rc
}

# The synthetic case subprocesses source this file to exercise the selector
# directly after their shared preflight. CLI callers cannot select fixture mode.
if [ "${BASH_SOURCE[0]}" != "$0" ]; then
  return 0
fi
if [ "${1:-}" = "--self-test" ]; then
  self_test
  exit $?
fi
select_modules
