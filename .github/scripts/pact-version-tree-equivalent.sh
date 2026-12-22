#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# ---------------------------------------------------------------------------------------
# Are two commits BYTE-IDENTICAL in everything that builds one service's image? (issue #3432)
#
# THE DEADLOCK THIS OPENS, WITHOUT WEAKENING THE GATE
# Pacts are published by each service's own services-ci PUSH lane. A `workflow_dispatch`
# reconcile builds `sandbox-${GITHUB_SHA::8}` from the CURRENT main tip — a commit services-ci
# never built for that service — so no pact version exists for it, and #3318 correctly REFUSES:
# asking the broker about a different commit is not a gate. Measured on run 30761923908:
# 54 of 54 services refused, `deployable=[]`. Reconcile is the ONLY mechanism for re-driving
# services that missed their push deploy, and it is needed exactly when many are stranded —
# which is exactly when it is guaranteed to deploy nothing.
#
# #3318's objection is to answering about a DIFFERENT commit. It does not apply when the two
# commits are not different in any way that could reach this service's artifact. So instead of
# borrowing a verdict on faith, PROVE the equivalence from git and only then ask the broker
# about the sha that actually has a published version. Different in any relevant byte ⇒ today's
# REFUSE, unchanged. This strengthens the argument rather than widening the exception.
#
# WHAT "RELEVANT" MEANS — MEASURED, NOT ASSUMED
# auto-deploy's image is assembled (auto-deploy.yml, `Docker push (parallel)`) from exactly:
#   * `<svc>/build/quarkus-app`      — the output of `:<svc>:quarkusBuild`
#   * `<svc>/build/reports/bom.json` — the output of `:<svc>:cyclonedxBom`
#   * `.github/workflows/Dockerfile.deploy` — copied in verbatim as the Dockerfile
#   * `openbank-infra/docker/golden-runtime/` and `.github/scripts/build-golden-runtime.sh`
#     — shared runtime image inputs
#   * an `EXPOSE` line grepped out of `<svc>/Dockerfile`
# The workflow also supplies augmentation-time build inputs (including ANALYTICS_SINK_TYPE and
# AGENT_SVID_NONCE_STORE); those values are compared separately below.
#
# THE DEFAULT IS THE DESIGN: UNRECOGNISED ⇒ NOT EQUIVALENT
# An include-list of "things that matter" fails silently in the dangerous direction — a shared
# input nobody listed is ignored, the trees compare equal, and the verdict is borrowed for a
# commit that really did change the artifact. So every changed path is classified into exactly
# three buckets: IN SCOPE (compared), KNOWN-IRRELEVANT (justified below), or UNRECOGNISED —
# and an UNRECOGNISED path is a refusal. A directory added to this repo tomorrow blocks the
# equivalence until someone classifies it, instead of being waved through.
#
# WHY THESE PATHS ARE KNOWN-IRRELEVANT
#   openbank-infra/  gitops manifests + terraform. Not a Gradle module (absent from
#                    settings.gradle.kts); except the golden runtime inputs above, it cannot change the
#                    artifact. It is also the one tree that moves on EVERY deploy, so counting it
#                    would make equivalence essentially unreachable — but the reason it is
#                    excluded is that it is not a build input, not that excluding it is
#                    convenient. Runtime CONFIG has never been within can-i-deploy's scope on any
#                    path, push included; this does not narrow the gate.
#   .github/         CI definitions. Dockerfile.deploy and the runtime builder are in scope; augmentation-time build
#                    properties in auto-deploy.yml are compared separately. Other workflow
#                    orchestration edits do not change those properties.
#   docs/ pacts/ perf/ fuzz/ scripts/ LICENSES/ .security/ .devcontainer/ .clusterfuzzlite/
#                    documentation, committed pact artefacts, load tests, fuzz harnesses,
#                    operator scripts, licence texts — none is read by `:<svc>:quarkusBuild`.
#                    (A `pacts/` change for THIS service always rides with a `<svc>/src/test`
#                    change, which is in scope.)
#   openbank-admin-ui/ openbank-api-gateway/ openbank-developer-portal/
#   openbank-document-renderer/
#                    not Gradle modules; separate build + deploy pipelines.
#   another service's module directory
#                    a sibling module this one does not declare a `project(":…")` dependency on
#                    cannot enter its compile classpath. The dependency graph is derived from the
#                    build files here, not listed, for the same reason libs-change-dependents.sh
#                    derives it (#2983) — a hand-kept mapping rots.
#   root *.md and repo metadata (LICENSE, NOTICE, REUSE.toml, CITATION.cff, CODEOWNERS,
#                    codecov.yml, .gitignore, .gitattributes, .editorconfig, .gitleaks.toml,
#                    .trivyignore, .pre-commit-config.yaml, release-please config + manifest)
#                    prose and tooling config. Every OTHER root-level file is in scope: root is
#                    where build.gradle.kts, settings.gradle.kts, gradle.properties and gradlew
#                    live, so the safe default there is "counts".
#
# WHY OVER-BROAD ON THE SHARED MODULES
# Every `openbank-libs*` module is compared for every service, whether or not this service
# declares it. libs-change-dependents.sh's narrower derivation is right for deciding what to
# REBUILD; here a miss is a false green, so the cheap direction is the safe one.
#
# WHY ANCESTRY IS REQUIRED
# Tree equality alone is symmetric and would be satisfied by a revert or a rewritten history.
# Requiring the pact commit to be an ANCESTOR of the commit being deployed keeps the claim to
# what it is meant to be — "main moved, but not through anything this service is built from".
#
# WHY THE EXIT CODE IS THE ANSWER
# Exit 0 means EQUIVALENT and nothing else does. A usage error, a missing object, an
# unclassifiable path or an outright crash all exit non-zero, so a caller that keys on the exit
# status fails closed to today's REFUSE without needing to parse anything.
#
# THE PROVIDER-TEST OVERLAY MODE (--own-test-overlay, #11597)
# prove-pact-provider-version.sh verifies an older provider version P with the provider's TEST
# tree taken from a later main commit F (new @State handlers land test-only, and a service is
# not rebuilt for a test-only change, so P is otherwise stuck without them). That caller replaces
# `<svc>/src/test` wholesale, so that one subtree is the only thing allowed to differ; every other
# input above — the rest of `<svc>/` (src/main, resources, build.gradle.kts, Dockerfile,
# version.txt, CHANGELOG.md), every shared module, build-logic, gradle/, root build files — must
# still be the same git object. One definition of "production build input", not a second copy.
#
# Usage:
#   pact-version-tree-equivalent.sh [--own-test-overlay] <service> <pact_sha> <dispatch_sha>
#   pact-version-tree-equivalent.sh --self-test
#
# Prints one TAB-separated line: EQUIVALENT|DIFFERENT<TAB><human reason>.
set -uo pipefail

verdict() { printf '%s\t%s\n' "$1" "$2"; }
differs() { verdict DIFFERENT "$1"; exit 1; }

# Root-level files that are prose or tooling metadata, never a build input. Everything else at
# root counts — see the header: root is where the build config lives.
ROOT_IGNORE_RE='^([^/]+\.md|LICENSE|NOTICE|REUSE\.toml|CITATION\.cff|CODEOWNERS|codecov\.yml|\.gitignore|\.gitattributes|\.editorconfig|\.gitleaks\.toml|\.trivyignore|\.pre-commit-config\.yaml|release-please-config\.json|\.release-please-manifest\.json)$'

# Top-level directories that cannot reach a service image. Justified one by one in the header.
IGNORED_DIR_RE='^(docs|pacts|perf|fuzz|scripts|LICENSES|openbank-contracts|openbank-infra|openbank-admin-ui|openbank-api-gateway|openbank-developer-portal|openbank-document-renderer|\.security|\.devcontainer|\.clusterfuzzlite|\.github)/'

# The Dockerfile is copied into every image. Workflow build properties are compared separately
# below so unrelated orchestration edits do not strand older Pact versions.
GITHUB_IN_SCOPE=(.github/workflows/Dockerfile.deploy .github/scripts/build-golden-runtime.sh)

# Non-module directories that ARE build inputs for every module.
GLOBAL_IN_SCOPE_DIRS=(gradle config build-logic openbank-infra/docker/golden-runtime)

# Which subpaths of a DEPENDENCY module are compile inputs. Not a new opinion: this is the repo's
# own definition, from libs-change-dependents.sh (`^<module>/(src/main|build.gradle.kts)` plus the
# global `openbank-libs/gradle/` version catalog). Declared external resource copies are
# compared independently below; governance data is otherwise outside the compile classpath.
# Comparing the whole directory instead is not free caution: measured 2026-08-03, all 32
# services with a main-tagged pact version were refused, and 12 of them ONLY because four files
# under openbank-libs/governance/ had moved. The service's OWN directory is still compared whole.
DEP_SUBPATHS=(src/main build.gradle.kts gradle)

# ── git helpers ────────────────────────────────────────────────────────────────────────
commit_exists() { git rev-parse -q --verify "$1^{commit}" >/dev/null 2>&1; }

# Tree/blob object id of a path at a commit, or the literal ABSENT when the path is not there.
# ABSENT vs ABSENT compares equal, which is correct: a path missing from both sides did not move.
obj_at() { git rev-parse -q --verify "$1:$2" 2>/dev/null || echo ABSENT; }

# Resolve the ordered query list in one Git process, retaining an answer only after
# the entire response has been validated. A broken/short/extra response is not a
# pair of missing objects. Independently confirm missing paths with the original
# lookup: a false `missing` response must never make existing build inputs equal.
batch_objects() {
  local queries="$1" rows pending row query object result="" actual
  # Keep line terminators so command substitution cannot hide extra empty rows.
  rows="$(printf '%s\n' "$queries" | git cat-file '--batch-check=%(objectname)' 2>/dev/null && printf '\001')" || return 1
  rows="${rows%$'\001'}"
  pending="$rows"
  while IFS= read -r query; do
    [ -n "$pending" ] || return 1
    row="${pending%%$'\n'*}"
    case "$pending" in *$'\n'*) pending="${pending#*$'\n'}" ;; *) return 1 ;; esac
    if [ "$row" = "$query missing" ]; then
      actual="$(obj_at "${query%%:*}" "${query#*:}")"
      [ "$actual" = ABSENT ] || return 1
      object=ABSENT
    else
      case "$row" in ''|*[!0-9a-f]*) return 1 ;; esac
      [ "${#row}" -eq 40 ] || [ "${#row}" -eq 64 ] || return 1
      object="$row"
    fi
    result="${result:+$result$'\n'}$object"
  done <<< "$queries"
  [ -z "$pending" ] || return 1
  printf '%s\n' "$result"
}

# Top-level directories that are Gradle modules at this commit.
# ONE ls-tree over `<every top-level dir>/build.gradle.kts`, not a `git cat-file` per directory:
# the per-directory loop cost ~7 s of the ~8 s per call (78 modules of ~120 dirs), which made the
# reconcile probe — one call per pinned service — take ~9 min a tick. Same answer, measured.
module_dirs_at() {
  local sha="$1" d
  local specs=()
  while IFS= read -r d; do
    [ -n "$d" ] && specs+=("$d/build.gradle.kts")
  done < <(git ls-tree -d --name-only "$sha" 2>/dev/null)
  [ "${#specs[@]}" -gt 0 ] || return 0
  git ls-tree --name-only "$sha" -- "${specs[@]}" 2>/dev/null | cut -d/ -f1
}

# `project(":x")` declarations in one module's build file, as bare module names.
project_deps_at() {
  git show "$1:$2/build.gradle.kts" 2>/dev/null \
    | command grep -oE 'project\("[:][A-Za-z0-9._-]+"\)' \
    | sed -E 's/project\("://; s/"\)//' \
    | sort -u
}

# Transitive closure of `project(":…")` from one module, plus every openbank-libs* module.
# Over-broad on the libs by design (see header).
in_scope_modules() {
  # Two statements, not one: bash 3.2 (the macOS system bash) expands every word of a `local`
  # before performing any of the assignments, so `local root="$2" queue="$root"` reads an unset
  # `root` and dies under `set -u`.
  local sha="$1" root="$2" seen="" cur dep m
  local queue="$root"
  while [ -n "$queue" ]; do
    cur="${queue%%$'\n'*}"; queue="${queue#"$cur"}"; queue="${queue#$'\n'}"
    case $'\n'"$seen"$'\n' in *$'\n'"$cur"$'\n'*) continue ;; esac
    seen="${seen:+$seen$'\n'}$cur"
    for dep in $(project_deps_at "$sha" "$cur"); do
      git cat-file -e "$sha:$dep/build.gradle.kts" 2>/dev/null && queue="${queue:+$queue$'\n'}$dep"
    done
  done
  for m in $(module_dirs_at "$sha"); do
    case "$m" in openbank-libs*) case $'\n'"$seen"$'\n' in *$'\n'"$m"$'\n'*) ;; *) seen="$seen"$'\n'"$m" ;; esac ;; esac
  done
  printf '%s\n' "$seen" | command grep -v '^$' | sort -u
}

# The children of <dir> at either commit (union), one repo-relative path per line.
children_at_either() {
  local dir="$1" a="$2" b="$3"
  { git ls-tree --name-only "$a" -- "$dir/" 2>/dev/null; git ls-tree --name-only "$b" -- "$dir/" 2>/dev/null; } | sort -u
}

# The service's own scope. Whole directory normally; with OWN_TEST_OVERLAY=1 every child of
# `<svc>` and of `<svc>/src` EXCEPT `<svc>/src/test`, so that subtree alone may differ.
own_scope() {
  local svc="$1" a="$2" b="$3" c
  if [ "${OWN_TEST_OVERLAY:-0}" != 1 ]; then printf '%s\n' "$svc"; return; fi
  for c in $(children_at_either "$svc" "$a" "$b"); do
    [ "$c" = "$svc/src" ] && continue
    printf '%s\n' "$c"
  done
  for c in $(children_at_either "$svc/src" "$a" "$b"); do
    [ "$c" = "$svc/src/test" ] && continue
    printf '%s\n' "$c"
  done
}

# ── the decision ───────────────────────────────────────────────────────────────────────
# A SELF-BUILT service (auto-deploy.yml SELF_BUILT_SERVICES, e.g. the Python document-renderer)
# is built by `docker buildx build -f <svc>/Dockerfile <svc>`: the build context IS the service
# directory and nothing else reaches the image (no Gradle, no Dockerfile.deploy, no shared libs).
# So it is equivalent exactly when that directory is the same git tree at both commits. Every
# precondition below fails CLOSED: if the input set cannot be determined, the verdict is DIFFERENT.
self_built_equivalent() {
  local svc="$1" pact_sha="$2" dispatch_sha="$3" decl n a b df srcs src
  decl="$(git show "$dispatch_sha:.github/workflows/auto-deploy.yml" 2>/dev/null \
    | grep -E '^[[:space:]]+SELF_BUILT_SERVICES:[[:space:]]*' || true)"
  n="$(printf '%s\n' "$decl" | grep -c . || true)"
  [ "$n" -eq 1 ] \
    || differs "${svc} is not a Gradle module and SELF_BUILT_SERVICES is not declared exactly once at ${dispatch_sha:0:8} — cannot derive what it is built from"
  case " $(printf '%s' "$decl" | sed -E 's/^[^:]*:[[:space:]]*//; s/["'"'"']//g') " in
    *" ${svc} "*) ;;
    *) differs "${svc} is neither a Gradle module nor declared in SELF_BUILT_SERVICES — cannot derive what it is built from" ;;
  esac
  for b in "$pact_sha" "$dispatch_sha"; do
    git cat-file -e "$b:$svc/Dockerfile" 2>/dev/null \
      || differs "self-built ${svc} has no Dockerfile at ${b:0:8} — build input set cannot be determined"
  done
  # The context is the service directory, so a COPY/ADD source that leaves it (.., absolute,
  # URL) would be an input this proof cannot see.
  df="$(git show "$dispatch_sha:$svc/Dockerfile")"
  srcs="$(printf '%s\n' "$df" | grep -iE '^[[:space:]]*(COPY|ADD)[[:space:]]' | grep -viE -- '--from=' || true)"
  while IFS= read -r src; do
    [ -n "$src" ] || continue
    # Sources only: drop COPY/ADD, --flags and the final token (the in-image destination).
    src="$(printf '%s\n' "$src" | awk '{n=0; for(i=2;i<=NF;i++) if($i !~ /^--/) t[++n]=$i; for(i=1;i<n;i++) printf "%s ", t[i]}')"
    case " $src" in
      *..*|*" /"*|*http://*|*https://*) differs "self-built ${svc} Dockerfile has a COPY/ADD source outside its own directory (${src}) — input set cannot be determined" ;;
    esac
  done <<< "$srcs"
  a="$(obj_at "$pact_sha" "$svc")"; b="$(obj_at "$dispatch_sha" "$svc")"
  [ "$a" != ABSENT ] && [ "$b" != ABSENT ] \
    || differs "self-built ${svc} directory is absent at ${pact_sha:0:8} or ${dispatch_sha:0:8}"
  [ "$a" = "$b" ] \
    || differs "${svc} (self-built build context) differs between ${pact_sha:0:8} and ${dispatch_sha:0:8} (${a:0:8} vs ${b:0:8})"
  verdict EQUIVALENT \
    "self-built ${svc}: its whole build context directory is the same git tree at ${pact_sha:0:8} and ${dispatch_sha:0:8}, and ${pact_sha:0:8} is an ancestor"
  exit 0
}

equivalent() {
  local svc="$1" pact_sha="$2" dispatch_sha="$3"

  commit_exists "$pact_sha" \
    || differs "pact version ${pact_sha} is not a commit in this checkout — nothing to compare against, so the verdict cannot be transferred"
  commit_exists "$dispatch_sha" \
    || differs "dispatch sha ${dispatch_sha} is not a commit in this checkout"

  git merge-base --is-ancestor "$pact_sha" "$dispatch_sha" 2>/dev/null \
    || differs "pact version ${pact_sha} is not an ancestor of ${dispatch_sha} — history diverged or was rewritten, so 'main moved forward without touching this service' is not what happened"

  if ! git cat-file -e "$dispatch_sha:$svc/build.gradle.kts" 2>/dev/null; then
    self_built_equivalent "$svc" "$pact_sha" "$dispatch_sha"
    return
  fi

  # These values are read by @IfBuildProperty during augmentation. Compare the values from
  # both workflow revisions rather than the whole workflow blob: orchestration-only edits do
  # not change the build, but changing either property invalidates older-Pact reuse.
  workflow_build_inputs_at() {
    local rev="$1" key matches count
    for key in ANALYTICS_SINK_TYPE AGENT_SVID_NONCE_STORE; do
      matches="$(git show "$rev:.github/workflows/auto-deploy.yml" 2>/dev/null \
        | grep -E "^[[:space:]]+${key}:[[:space:]]*" | sed -E 's/^[[:space:]]*//' || true)"
      count="$(printf '%s\n' "$matches" | grep -c . || true)"
      [ "$count" -eq 1 ] || return 1
      printf '%s\n' "$matches"
    done
  }
  local old_build_inputs new_build_inputs
  old_build_inputs="$(workflow_build_inputs_at "$pact_sha")" \
    || differs "cannot unambiguously read augmentation-time build properties from Pact workflow"
  new_build_inputs="$(workflow_build_inputs_at "$dispatch_sha")" \
    || differs "cannot unambiguously read augmentation-time build properties from reconcile workflow"
  [ "$old_build_inputs" = "$new_build_inputs" ] \
    || differs "augmentation-time service build properties changed between ${pact_sha:0:8} and ${dispatch_sha:0:8}"

  # External resources copied by processResources are image bytes too. Derive them
  # from both revisions, including dependency modules, before classifying sibling data
  # as irrelevant. No Gradle/PR code is evaluated and unknown resource syntax refuses.
  local resource_helper resource_root resource_module resource_modules resource_result
  local resource_args=()
  resource_helper="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/runtime_resource_inputs.py"
  resource_root="$(git rev-parse --show-toplevel)" || differs "cannot resolve resource input repository"
  resource_modules="$( { in_scope_modules "$pact_sha" "$svc"; in_scope_modules "$dispatch_sha" "$svc"; } | sort -u)"
  for resource_module in $resource_modules; do resource_args+=(--service "$resource_module"); done
  resource_result="$(python3 "$resource_helper" --root "$resource_root" --compare \
    "${resource_args[@]}" --base "$pact_sha" --head "$dispatch_sha" 2>&1)" \
    || differs "packaged resource inputs changed or cannot be proven: ${resource_result}"

  # 1. Build the list of in-scope PATHS: this service whole, each dependency module's compile
  #    inputs, the global build directories, and the two `.github/` files that reach the image.
  local scope="" m d a b
  scope="$(own_scope "$svc" "$pact_sha" "$dispatch_sha")"
  for m in $(in_scope_modules "$dispatch_sha" "$svc"); do
    [ "$m" = "$svc" ] && continue
    for d in "${DEP_SUBPATHS[@]}"; do scope="$scope"$'\n'"$m/$d"; done
  done
  for d in "${GLOBAL_IN_SCOPE_DIRS[@]}" "${GITHUB_IN_SCOPE[@]}"; do scope="$scope"$'\n'"$d"; done

  # 2. Each of them must be the same git object at both commits. A tree object id is a recursive
  #    hash of the whole subtree, so this is byte-equality of every file under it — including mode
  #    changes and renames, which a name-only diff would not show.
  local ordered_scope queries="" objects
  ordered_scope="$(printf '%s\n' "$scope" | command grep -v '^$' | sort -u)"
  for d in $ordered_scope; do
    queries="${queries:+$queries$'\n'}$pact_sha:$d"$'\n'"$dispatch_sha:$d"
  done
  objects="$(batch_objects "$queries")" \
    || differs "could not read build input objects — refusing an incomplete or invalid Git batch response"
  for d in $ordered_scope; do
    a="${objects%%$'\n'*}"; objects="${objects#*$'\n'}"
    b="${objects%%$'\n'*}"; objects="${objects#*$'\n'}"
    [ "$a" = "$b" ] || differs "${d} differs between ${pact_sha:0:8} and ${dispatch_sha:0:8} (${a:0:8} vs ${b:0:8}) — it is a build input of ${svc}"
  done

  # 3. Classify every remaining changed path. Anything this script cannot place is a refusal.
  local p top changed covered s
  local checked_assistant_readers=0
  changed="$(git diff --name-only "$pact_sha" "$dispatch_sha" 2>/dev/null)" \
    || differs "could not diff ${pact_sha} against ${dispatch_sha}"
  while IFS= read -r p; do
    [ -n "$p" ] || continue
    # The admin UI is an explicitly independent Node application, not a JVM build
    # input. Its dynamic-route brackets must not invalidate a JVM tree proof.
    # Keep the strict path handling below for JVM source and unknown directories.
    case "$p" in openbank-admin-ui/*) continue ;; esac
    # `own_scope` and the scope comparison below use shell words. A changed path containing
    # whitespace or Git's C-quoted characters could be split into nonexistent paths, then fall
    # through the Gradle-module classifier as irrelevant. Refuse unhandled names until the whole
    # proof uses NUL-delimited paths end to end; never claim byte equivalence for such a path.
    case "$p" in *[!A-Za-z0-9_./-]*) differs "changed path ${p} has a name this proof cannot compare safely" ;; esac
    # Overlay mode: the caller replaces exactly this subtree from the later commit.
    if [ "${OWN_TEST_OVERLAY:-0}" = 1 ]; then
      case "$p" in "$svc"/src/test/*) continue ;; esac
    fi
    case "$p" in */*) top="${p%%/*}" ;; *) top="" ;; esac
    if [ -z "$top" ]; then
      # A root-level file. Default is IN SCOPE, so a build-config file cannot slip past; step 1
      # does not cover root files, so compare it here.
      command grep -qE "$ROOT_IGNORE_RE" <<< "$p" && continue
      a="$(obj_at "$pact_sha" "$p")"; b="$(obj_at "$dispatch_sha" "$p")"
      [ "$a" = "$b" ] || differs "root file ${p} differs — root is where the build configuration lives, so it counts"
      continue
    fi
    # Under an in-scope path: already compared byte-for-byte in step 2 (and equal, or we exited).
    covered=0
    while IFS= read -r s; do
      [ -n "$s" ] || continue
      case "$p" in "$s"|"$s"/*) covered=1; break ;; esac
    done <<< "$scope"
    [ "$covered" = 1 ] && continue
    case "$p" in
      integrations/assistant-plugins/*)
        if [ "$checked_assistant_readers" = 0 ]; then
          # Load the exact package inventory from the trusted runner, never the candidate.
          local proof_dir ref grep_status
          local reader_paths=(build.gradle.kts settings.gradle.kts build-logic .github/workflows/Dockerfile.deploy)
          proof_dir="$(dirname "$resource_helper")"
          # shellcheck source=service-ci-pact-modules.sh
          source "$proof_dir/service-ci-pact-modules.sh" || differs "cannot read the trusted assistant package inventory"
          for m in $resource_modules; do reader_paths+=("$m/build.gradle.kts" "$m/src"); done
          # Some services read these files as test fixtures. Refuse even a directory-level
          # reference in build logic, production or tests, including the test overlay revision.
          for ref in "$pact_sha" "$dispatch_sha"; do
            git grep -IlF -e 'integrations' -e 'assistant-plugins' "$ref" -- "${reader_paths[@]}" >/dev/null
            grep_status=$?
            case "$grep_status" in
              0) differs "assistant package may be read by ${svc} or one of its build inputs" ;;
              1) ;;
              *) differs "cannot prove whether ${svc} reads the assistant package" ;;
            esac
          done
          checked_assistant_readers=1
        fi
        if is_assistant_package_path "$p"; then continue; fi
        ;;
    esac
    command grep -qE "$IGNORED_DIR_RE" <<< "$p" && continue
    # Inside a Gradle module directory, but not one of its compile inputs: either a sibling module
    # this service does not depend on, or a dependency's src/test, docs, governance data, version.txt
    # or CHANGELOG.md — none of which is read by `:<svc>:quarkusBuild`.
    if git cat-file -e "$dispatch_sha:$top/build.gradle.kts" 2>/dev/null \
       || git cat-file -e "$pact_sha:$top/build.gradle.kts" 2>/dev/null; then
      continue
    fi
    differs "changed path ${p} is in neither the build inputs of ${svc} nor the justified known-irrelevant set — refusing rather than guessing what a new top-level directory does"
  done <<< "$changed"

  verdict EQUIVALENT \
    "${svc} and every build input of it are byte-identical at ${pact_sha:0:8} and ${dispatch_sha:0:8} (same git tree objects), and ${pact_sha:0:8} is an ancestor — the published verdict is about the same source, so it is not a verdict about a different commit"
  exit 0
}

# ── self-test ──────────────────────────────────────────────────────────────────────────
# Built on REAL git objects in a throwaway repo, because the whole script is git plumbing: a
# mocked `git` would test the mock. Each case asserts the DIRECTION as well as the verdict — a
# harness that only ever sees the equivalent case cannot notice the rule being deleted.
selftest() {
  # Fixture commits belong to a separate repo, not a caller's gate index or object store.
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR
  local me tmp fail=0
  me="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN

  (
    set -e
    cd "$tmp"
    git init -q .
    git config user.email selftest@example.com
    git config user.name selftest
    git config commit.gpgsign false
    mkdir -p svc-a/src/main openbank-libs-domain/src/main svc-b/src/main docs openbank-infra/gitops \
             gradle config build-logic openbank-contracts .github/workflows
    printf 'implementation(project(":openbank-libs-domain"))\n' > svc-a/build.gradle.kts
    printf 'x\n' > svc-b/build.gradle.kts
    printf 'x\n' > openbank-libs-domain/build.gradle.kts
    printf 'x\n' > build.gradle.kts
    printf 'x\n' > settings.gradle.kts
    printf 'x\n' > gradle/verification-metadata.xml
    printf 'x\n' > config/detekt.yml
    printf 'x\n' > build-logic/build.gradle.kts
    printf 'x\n' > openbank-contracts/api.yaml
    printf 'x\n' > .github/workflows/Dockerfile.deploy
    printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n  OTHER_SETTING: one\n' > .github/workflows/auto-deploy.yml
    printf 'x\n' > svc-a/src/main/A.kt
    printf 'x\n' > svc-b/src/main/B.kt
    printf 'x\n' > openbank-libs-domain/src/main/D.kt
    printf 'x\n' > docs/README.md
    printf 'x\n' > README.md
    printf 'x\n' > openbank-infra/gitops/app.yaml
    git add -A && git commit -qm base
  ) || { echo "selftest FAIL: could not build the fixture repo" >&2; return 1; }

  local base; base="$(git -C "$tmp" rev-parse HEAD)"

  # Helper: commit a change and return the new sha.
  _commit() { ( cd "$tmp" && mkdir -p "$(dirname "$1")" && printf '%s\n' "$2" > "$1" && git add -A && git commit -qm "$1" ) >/dev/null && git -C "$tmp" rev-parse HEAD; }
  _run() { ( cd "$tmp" && bash "$me" "$@" ); }

  _expect() { # <label> <expected EQUIVALENT|DIFFERENT> <args...>
    local label="$1" want="$2"; shift 2
    local out rc got
    out="$(_run "$@" 2>&1)"; rc=$?
    got="$(printf '%s' "$out" | head -1 | cut -f1)"
    if [ "$got" != "$want" ]; then
      echo "selftest FAIL: ${label}: expected ${want}, got '${got}' (rc=${rc})" >&2; fail=1; return
    fi
    # Verdict and exit code must agree, or a caller keying on either one is reading a
    # different answer from the one printed.
    if [ "$want" = EQUIVALENT ] && [ "$rc" -ne 0 ]; then
      echo "selftest FAIL: ${label}: printed EQUIVALENT but exited ${rc}" >&2; fail=1
    fi
    if [ "$want" = DIFFERENT ] && [ "$rc" -eq 0 ]; then
      echo "selftest FAIL: ${label}: printed DIFFERENT but exited 0" >&2; fail=1
    fi
  }

  # 1. Nothing changed at all.
  _expect "identical commits" EQUIVALENT svc-a "$base" "$base"

  # 2. Only another service, docs, gitops and a root .md moved — the reconcile case this exists
  #    for. It MUST be equivalent or the fix delivers nothing.
  local s; s="$(_commit svc-b/src/main/B.kt changed)"
  s="$(_commit docs/README.md changed)"
  s="$(_commit openbank-infra/gitops/app.yaml changed)"
  s="$(_commit README.md changed)"
  _expect "unrelated service + docs + gitops + root markdown" EQUIVALENT svc-a "$base" "$s"

  # Every later case compares against its IMMEDIATE predecessor, so each one isolates exactly one
  # changed path. Chaining them all back to `base` would make every case DIFFERENT for the reason
  # the previous case introduced, and the assertions would pass while proving nothing.
  local prev="$s"

  # 3. This service's own source moved.
  local s3; s3="$(_commit svc-a/src/main/A.kt changed)"
  _expect "the service's own source changed" DIFFERENT svc-a "$prev" "$s3"
  # ...and the equivalence for the OTHER service still holds over the same pair, which proves the
  # comparison is per-service and not a blanket "did anything change".
  _expect "svc-b is unaffected by svc-a's change" EQUIVALENT svc-b "$prev" "$s3"

  # 4. A shared library moved. This is the case an under-broad scope gets wrong.
  local s4; s4="$(_commit openbank-libs-domain/src/main/D.kt changed)"
  _expect "shared libs module changed" DIFFERENT svc-a "$s3" "$s4"
  # ...including for a service that does NOT declare it, because libs is deliberately over-broad.
  _expect "shared libs change counts even without a declaration" DIFFERENT svc-b "$s3" "$s4"

  # 4b. A shared module's NON-compile subtree. This is the narrowing that makes the whole feature
  #     reachable — measured 2026-08-03, 12 of 32 services were refused for nothing but four files
  #     under openbank-libs/governance/ — so it needs a case in both directions, not just the
  #     src/main one above.
  local s4b; s4b="$(_commit openbank-libs-domain/governance/data.yaml changed)"
  _expect "shared module governance data changed" EQUIVALENT svc-a "$s4" "$s4b"
  local s4c; s4c="$(_commit openbank-libs-domain/src/test/T.kt changed)"
  _expect "shared module test source changed" EQUIVALENT svc-a "$s4b" "$s4c"
  # ...but the service's OWN tree is compared whole, tests included: its consumer pact is generated
  # from those tests, so a change there is a change to what was published.
  local s4d; s4d="$(_commit svc-a/src/test/T.kt changed)"
  _expect "the service's own test source changed" DIFFERENT svc-a "$s4c" "$s4d"

  # 5. Root build configuration.
  local s5; s5="$(_commit settings.gradle.kts changed)"
  _expect "root settings.gradle.kts changed" DIFFERENT svc-a "$s4d" "$s5"

  # 6. The Dockerfile that is copied into the image.
  local s6; s6="$(_commit .github/workflows/Dockerfile.deploy changed)"
  _expect "Dockerfile.deploy changed" DIFFERENT svc-a "$s5" "$s6"
  local runtime_recipe runtime_builder runtime_probe runtime_unrelated
  runtime_recipe="$(_commit openbank-infra/docker/golden-runtime/Dockerfile changed)"
  _expect "golden runtime Dockerfile changed" DIFFERENT svc-a "$s6" "$runtime_recipe"
  runtime_builder="$(_commit .github/scripts/build-golden-runtime.sh changed)"
  _expect "golden runtime builder changed" DIFFERENT svc-a "$runtime_recipe" "$runtime_builder"
  runtime_probe="$(_commit openbank-infra/docker/golden-runtime/HealthProbe.java changed)"
  _expect "golden runtime probe changed" DIFFERENT svc-a "$runtime_builder" "$runtime_probe"
  runtime_unrelated="$(_commit openbank-infra/docker/golden-runtime-backup/Dockerfile changed)"
  _expect "unrelated infrastructure changed" EQUIVALENT svc-a "$runtime_probe" "$runtime_unrelated"
  local s6b
  s6b="$(cd "$tmp" && printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n  OTHER_SETTING: two\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'workflow orchestration changed' \
      && git rev-parse HEAD)"
  _expect "unrelated auto-deploy orchestration changed" EQUIVALENT svc-a "$runtime_unrelated" "$s6b"
  local s6c
  s6c="$(cd "$tmp" && printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: memory\n  OTHER_SETTING: two\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'augmentation input changed' \
      && git rev-parse HEAD)"
  _expect "augmentation-time build input changed" DIFFERENT svc-a "$s6b" "$s6c"
  # 7. A `.github/` path that is NOT a build input must not block.
  local s7; s7="$(_commit .github/workflows/security.yml changed)"
  _expect "an unrelated workflow changed" EQUIVALENT svc-a "$s6c" "$s7"

  # 8. A top-level directory this script has never heard of — the default that keeps an
  #    include-list from failing silently.
  local s8; s8="$(_commit brand-new-tree/thing.txt changed)"
  _expect "unrecognised new top-level directory" DIFFERENT svc-a "$s7" "$s8"

  local pkg reader changed_pkg unknown_pkg
  pkg="$(_commit integrations/assistant-plugins/listing.json metadata)"
  _expect "independent assistant package" EQUIVALENT svc-a "$s8" "$pkg"
  reader="$(_commit svc-a/src/test/Listing.kt 'val path = Path.of("..", "integrations", "assistant-plugins", "listing.json")')"
  changed_pkg="$(_commit integrations/assistant-plugins/listing.json updated)"
  _expect "assistant package used as a service fixture" DIFFERENT svc-a "$reader" "$changed_pkg"
  _expect "another service does not consume that fixture" EQUIVALENT svc-b "$reader" "$changed_pkg"
  unknown_pkg="$(_commit integrations/assistant-plugins/build.gradle.kts new)"
  _expect "unknown input next to a package manifest" DIFFERENT svc-b "$changed_pkg" "$unknown_pkg"

  # 9. A sha that does not exist.
  _expect "pact sha absent from the checkout" DIFFERENT svc-a 0000000000000000000000000000000000000000 "$base"
  _expect "dispatch sha absent from the checkout" DIFFERENT svc-a "$base" 0000000000000000000000000000000000000000

  # 10. Ancestry. The pair MUST be one that case 2 already proved EQUIVALENT forwards, or the
  #     assertion is vacuous: any pair that differs in scope would refuse for that reason and
  #     stay red with the ancestry rule deleted. Reversed, only ancestry can reject it.
  _expect "pact sha is not an ancestor" DIFFERENT svc-a "$s" "$base"

  # 11. Usage errors fail closed.
  _expect "missing arguments" DIFFERENT svc-a "$base"

  # 12. --own-test-overlay (#11597). KNOWN-POSITIVE: a pair differing only in the service's own
  #     src/test is equivalent in overlay mode — and the SAME pair must stay DIFFERENT without the
  #     flag (case 3b above), so the flag is what changes the answer, not a broken comparison.
  local o0 o1 o2 o3 o4 o5
  o0="$(_commit svc-a/src/main/A.kt overlay-base)"
  o1="$(_commit svc-a/src/test/T.kt overlay-test-only)"
  _expect "overlay: own src/test only" EQUIVALENT --own-test-overlay svc-a "$o0" "$o1"
  _expect "no overlay: own src/test only" DIFFERENT svc-a "$o0" "$o1"
  # KNOWN-NEGATIVES: each production input still refuses in overlay mode.
  o2="$(_commit svc-a/src/main/A.kt overlay-main)"
  _expect "overlay: own src/main changed" DIFFERENT --own-test-overlay svc-a "$o1" "$o2"
  o3="$(_commit svc-a/version.txt 9.9.9)"
  _expect "overlay: own version.txt changed" DIFFERENT --own-test-overlay svc-a "$o2" "$o3"
  o4="$(_commit openbank-libs-domain/src/main/D.kt overlay-libs)"
  _expect "overlay: shared libs src/main changed" DIFFERENT --own-test-overlay svc-a "$o3" "$o4"
  o5="$(_commit build-logic/build.gradle.kts overlay-logic)"
  _expect "overlay: build-logic changed" DIFFERENT --own-test-overlay svc-a "$o4" "$o5"
  # A src/ sibling that is not `test` (e.g. src/integrationTest, src/testFixtures) is NOT overlaid.
  local o6; o6="$(_commit svc-a/src/testFixtures/F.kt fixture)"
  _expect "overlay: own src/testFixtures added" DIFFERENT --own-test-overlay svc-a "$o5" "$o6"
  # A space splits `for c in $(git ls-tree ...)` into nonexistent scope entries. Without the
  # path-name refusal above, this production change was falsely reported EQUIVALENT.
  local o7; o7="$(_commit 'svc-a/Prod Config.txt' changed)"
  _expect "overlay: production file with a spaced name is refused" DIFFERENT --own-test-overlay svc-a "$o6" "$o7"

  local ui1 ui2
  ui1="$(_commit 'openbank-admin-ui/src/app/communication/edit/[personaKey]/page.tsx' first)"
  ui2="$(_commit 'openbank-admin-ui/src/app/communication/edit/[personaKey]/page.tsx' second)"
  _expect "unrelated admin-ui dynamic route is irrelevant" EQUIVALENT svc-a "$ui1" "$ui2"

  local unsafe1 unsafe2
  unsafe1="$(_commit 'new-build-system/[input].txt' first)"
  _expect "unknown bracketed path remains refused" DIFFERENT svc-a "$ui2" "$unsafe1"
  unsafe2="$(_commit 'svc-a/src/main/[input].kt' changed)"
  _expect "production bracketed path remains refused" DIFFERENT --own-test-overlay svc-a "$unsafe1" "$unsafe2"

  # Self-built (non-Gradle) service: equivalent iff its whole build-context directory is equal.
  local sb0 sb1 sb2 sb3 sb4
  sb0="$(cd "$tmp" && git checkout -q "$s6c" && mkdir -p svc-py \
      && printf 'FROM scratch\nCOPY app.py .\n' > svc-py/Dockerfile && printf 'x\n' > svc-py/app.py \
      && printf 'env:\n  SELF_BUILT_SERVICES: "svc-py"\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: memory\n  OTHER_SETTING: two\n' > .github/workflows/auto-deploy.yml \
      && git add -A && git commit -qm 'self-built base' >/dev/null && git rev-parse HEAD)"
  _expect "self-built: identical" EQUIVALENT svc-py "$sb0" "$sb0"
  sb1="$(_commit svc-b/src/main/B.kt unrelated-after-selfbuilt)"
  _expect "self-built: unrelated service moved" EQUIVALENT svc-py "$sb0" "$sb1"
  sb2="$(_commit svc-py/app.py changed)"
  _expect "self-built: own source changed" DIFFERENT svc-py "$sb1" "$sb2"
  sb3="$(_commit svc-py/tests/t.py new)"
  _expect "self-built: own new file changed" DIFFERENT svc-py "$sb2" "$sb3"
  _expect "self-built: undeclared non-gradle dir refused" DIFFERENT docs "$sb0" "$sb1"
  sb4="$(cd "$tmp" && printf 'FROM scratch\nCOPY ../shared/x .\n' > svc-py/Dockerfile && git add -A && git commit -qm escape >/dev/null && git rev-parse HEAD)"
  _expect "self-built: Dockerfile COPY escaping context fails closed" DIFFERENT svc-py "$sb4" "$sb4"

  # Keep the fail-closed workflow-input negatives last: each commit intentionally makes the
  # required inputs missing or ambiguous, so later known-positive cases must not inherit it.
  local s6d s6e s6f s6g
  s6d="$(cd "$tmp" && git checkout -q "$s6c" && printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'augmentation input missing' \
      && git rev-parse HEAD)"
  _expect "missing augmentation-time build input fails closed" DIFFERENT svc-a "$s6c" "$s6d"
  s6e="$(cd "$tmp" && printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: memory\n  AGENT_SVID_NONCE_STORE: redis\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'augmentation input duplicated' \
      && git rev-parse HEAD)"
  _expect "duplicate augmentation-time build input fails closed" DIFFERENT svc-a "$s6c" "$s6e"
  s6f="$(cd "$tmp" && git checkout -q "$s6c" && printf 'env:\n  AGENT_SVID_NONCE_STORE: redis\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'first augmentation input missing' \
      && git rev-parse HEAD)"
  _expect "first augmentation-time build input fails closed when missing" DIFFERENT svc-a "$s6c" "$s6f"
  s6g="$(cd "$tmp" && printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  ANALYTICS_SINK_TYPE: postgres\n  AGENT_SVID_NONCE_STORE: redis\n' > .github/workflows/auto-deploy.yml \
      && git add .github/workflows/auto-deploy.yml && git commit -qm 'first augmentation input duplicated' \
      && git rev-parse HEAD)"
  _expect "first augmentation-time build input fails closed when duplicated" DIFFERENT svc-a "$s6c" "$s6g"

  # Exercise the actual batch protocol, including a space in the object expression.
  # `%(rest)` must not be added to the format: it would split at that space.
  local spaced expected observed query_list
  spaced="$(_commit 'source with spaces.txt' 'space-bearing object')"
  query_list="$spaced:svc-a"$'\n'"$spaced:svc-a/src/main/A.kt"$'\n'"$spaced:source with spaces.txt"$'\n'"$spaced:missing-path"
  expected="$(cd "$tmp" && obj_at "$spaced" svc-a)"$'\n'"$(cd "$tmp" && obj_at "$spaced" svc-a/src/main/A.kt)"$'\n'"$(cd "$tmp" && obj_at "$spaced" 'source with spaces.txt')"$'\n'ABSENT
  if ! observed="$(cd "$tmp" && batch_objects "$query_list")" || [ "$observed" != "$expected" ]; then
    echo 'selftest FAIL: real batch tree/blob/space/missing answers differ from individual lookups' >&2; fail=1
  fi

  # SHA-256 repositories return 64-character object ids, not truncated SHA-1 ids.
  local sha256_dir="$tmp/sha256" sha256_commit
  if git init -q --object-format=sha256 "$sha256_dir" 2>/dev/null; then
    printf 'sha256 object\n' > "$sha256_dir/with spaces.txt"
    git -C "$sha256_dir" add 'with spaces.txt'
    git -C "$sha256_dir" -c user.email=selftest@example.com -c user.name=selftest \
      -c commit.gpgsign=false commit -qm base
    sha256_commit="$(git -C "$sha256_dir" rev-parse HEAD)"
    expected="$(cd "$sha256_dir" && obj_at "$sha256_commit" 'with spaces.txt')"
    if ! observed="$(cd "$sha256_dir" && batch_objects "$sha256_commit:with spaces.txt")" \
      || [ "${#expected}" -ne 64 ] || [ "$observed" != "$expected" ]; then
      echo 'selftest FAIL: SHA-256 batch result differs from individual lookup' >&2; fail=1
    fi
  else
    echo 'selftest FAIL: Git does not support the SHA-256 protocol fixture' >&2; fail=1
  fi

  # Inject failures only at the batch boundary. All other Git operations, including
  # independent missing-path checks, still run the real Git executable. Check each
  # malformed response directly at this boundary, without repeating the unrelated
  # commit/ancestry/dependency checks for every failure of the same helper.
  local real_git mode out rc
  real_git="$(command -v git)"
  mkdir -p "$tmp/bin"
  cat > "$tmp/bin/git" <<'BATCH_SHIM'
#!/usr/bin/env bash
if [ "${1:-}" = cat-file ] && [ "${2:-}" = '--batch-check=%(objectname)' ]; then
  queries="$(cat)"
  rows="$(printf '%s\n' "$queries" | "$PBT_REAL_GIT" "$@")" || exit $?
  case "$PBT_BATCH_FAULT" in
    nonzero) printf '%s\n' "$rows"; exit 9 ;;
    short) printf '%s\n' "$rows" | sed '$d' ;;
    extra) printf '%s\n%s\n' "$rows" "${rows%%$'\n'*}" ;;
    extra-empty) printf '%s\n\n' "$rows" ;;
    malformed) printf 'not-an-object-id\n%s\n' "${rows#*$'\n'}" ;;
    false-missing) printf '%s missing\n%s\n' "${queries%%$'\n'*}" "${rows#*$'\n'}" ;;
    *) exit 10 ;;
  esac
else
  exec "$PBT_REAL_GIT" "$@"
fi
BATCH_SHIM
  chmod +x "$tmp/bin/git"
  for mode in nonzero short extra extra-empty malformed false-missing; do
    out="$(cd "$tmp" && PATH="$tmp/bin:$PATH" PBT_REAL_GIT="$real_git" PBT_BATCH_FAULT="$mode" batch_objects "$query_list" 2>&1)"; rc=$?
    if [ "$rc" -eq 0 ] || [ -n "$out" ]; then
      echo "selftest FAIL: Git batch $mode accepted corrupt data or emitted a partial result: $out (rc=$rc)" >&2; fail=1
    fi
  done

  # The caller must turn that single failure contract into a DIFFERENT verdict,
  # rather than comparing two empty answers. One end-to-end fault proves propagation.
  out="$(PATH="$tmp/bin:$PATH" PBT_REAL_GIT="$real_git" PBT_BATCH_FAULT=nonzero _run svc-a "$base" "$base" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] || [[ "$out" != $'DIFFERENT\tcould not read build input objects'* ]]; then
    echo "selftest FAIL: Git batch failure did not propagate to the verdict: $out (rc=$rc)" >&2; fail=1
  fi

  [ "$fail" -eq 0 ] && echo "selftest OK: image inputs, test overlays, assistant package readers, Git batch integrity and failure propagation."
  return "$fail"
}

if [ "${1:-}" = "--self-test" ] || [ "${1:-}" = "--selftest" ]; then
  selftest
  exit $?
fi

OWN_TEST_OVERLAY=0
if [ "${1:-}" = "--own-test-overlay" ]; then OWN_TEST_OVERLAY=1; shift; fi

if [ $# -ne 3 ]; then
  verdict DIFFERENT "usage: $0 <service> <pact_sha> <dispatch_sha> — refusing rather than assuming equivalence"
  exit 2
fi

equivalent "$1" "$2" "$3"
