#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Sourced by Services CI for safe path classification and Pact module selection.
# Admin UI is a consumer but not a Gradle module; its trusted Pact workflow
# publishes the contract, and the provider remains in the service matrix.

# The service-CI recipe: the files the build job itself executes. DERIVED from what
# Services CI workflows reference (plus the selector's own sources), never a
# hand-kept list — a helper added to the recipe is in this set on the PR that adds it. A change
# here cannot alter a service's compile inputs, so it builds ONE canary (select-modules.sh),
# not the fleet. The bare `.github/scripts/` directory that the retry-helper `cp` loop yields
# is dropped: it would make every check script a recipe change.
service_ci_recipe_paths() {
  local -a workflows=(
    .github/workflows/services-ci.yml .github/workflows/services-ci-pr.yml
    .github/workflows/_service-ci.yml .github/workflows/_service-ci-pr.yml
    .github/workflows/_service-ci-build.yml .github/workflows/_service-ci-contract.yml
    .github/workflows/_service-ci-push-lane.yml
  )
  {
    printf '%s\n' "${workflows[@]}" \
      .github/scripts/service-ci-pact-modules.sh .github/scripts/service-ci-select-modules.sh \
      .github/scripts/service-ci-library-dependents.py .github/scripts/derive-fleet-scanning-test-modules.py \
      .github/scripts/filter-lib-test-only-paths.py .github/scripts/coverage-floor-only-diff.py \
      .github/scripts/owner-export-ownership.py \
      .github/scripts/heal-gradle-verification-failure.sh .github/scripts/retry-testcontainers-ebusy.sh \
      .github/scripts/retry-gradle-verification-cache.sh .github/scripts/service-ci-steps/
    grep -ohE '\.github/[A-Za-z0-9_./*-]+' "${workflows[@]}" 2>/dev/null \
      | sed -E 's#/\*(\.[a-z]+)?$#/#' | grep -vxE '\.github/(scripts|workflows|actions)/'
  } | sort -u
}

is_service_ci_recipe_path() {
  local p
  while IFS= read -r p; do
    [ -z "$p" ] && continue
    case "$p" in
      */) [[ "$1" == "$p"* ]] && return 0 ;;
      *)  [ "$1" = "$p" ] && return 0 ;;
    esac
  done <<< "$(service_ci_recipe_paths)"
  return 1
}

recipe_path_changed() {
  local f
  while IFS= read -r f; do
    [ -n "$f" ] && is_service_ci_recipe_path "$f" && return 0
  done <<< "$1"
  return 1
}

# This exact inventory describes the separately distributed assistant packages.
# Both Services CI and the image source proof use it; new files need classification.
is_assistant_package_path() {
  case "$1" in
    integrations/assistant-plugins/README.md|\
    integrations/assistant-plugins/assets/icon.png|\
    integrations/assistant-plugins/assets/icon.svg|\
    integrations/assistant-plugins/listing.json|\
    integrations/assistant-plugins/packages/.claude-plugin/marketplace.json|\
    integrations/assistant-plugins/packages/claude-code-plugin/.claude-plugin/plugin.json|\
    integrations/assistant-plugins/packages/claude-code-plugin/.mcp.json|\
    integrations/assistant-plugins/packages/claude-code-plugin/assets/icon.png|\
    integrations/assistant-plugins/packages/claude-connector-listing/assets/icon.png|\
    integrations/assistant-plugins/packages/claude-connector-listing/directory-listing.json|\
    integrations/assistant-plugins/packages/openai-plugin/.codex-plugin/plugin.json|\
    integrations/assistant-plugins/packages/openai-plugin/.mcp.json|\
    integrations/assistant-plugins/packages/openai-plugin/assets/icon.png|\
    integrations/assistant-plugins/packages/openai-plugin/assets/logo.png|\
    integrations/assistant-plugins/packages/openai-plugin/assets/logo.svg|\
    integrations/assistant-plugins/packages/openai-plugin/mcp.json|\
    integrations/assistant-plugins/packages/openai-plugin/plugin.json|\
    integrations/assistant-plugins/scripts/check.py|\
    integrations/assistant-plugins/scripts/generate.py|\
    integrations/assistant-plugins/scripts/test_check_registry.py)
      return 0 ;;
    *) return 1 ;;
  esac
}

is_inert_service_path() {
  # Direct JVM readers are still derived by the Services CI selector.
  if is_assistant_package_path "$1"; then return 0; fi

  # The external benchmark tools have their own python-lint and governance-script-unit-tests
  # gates. Limit this classification to their direct Python files, discoverable tests, and
  # profile prose. Both Services CI lanes still expand the original paths for Gradle resource
  # readers and JVM test readers. Other perf inputs retain the unknown-input fallback.
  if [[ ! -L "$1" ]] && [[ "$1" =~ ^perf/(scripts/[^/]+\.py|tests/test_[^/]+\.py|profiles/[^/]+\.md)$ ]]; then
    return 0
  fi
  # Historical Statement planning is a standalone tool; its tests run in governance
  # CI. Owner-export paths never reach here: owner_export_map attributes them first. Keep original paths for Gradle resources
  # and literal JVM readers, and keep unrecognized tool paths on the fallback.
  if [[ ! -L "$1" ]]; then
    case "$1" in
      scripts/statements/README.md|\
      scripts/statements/historical-backfill-capture.schema.json|\
      scripts/statements/historical_backfill_plan.py)
        return 0 ;;
    esac
  fi
  # Shared umbrella docs are consumed by the Admin UI image bundle, not by any
  # Gradle module. Keep this exact root-level Markdown set out of JVM builds;
  # nested docs and other shared-library files retain the conservative path.
  if [[ "$1" =~ ^openbank-libs/docs/[^/]+\.md$ ]]; then
    return 0
  fi

  case "$1" in
    docs/adr/0039-ledger-as-golden-source-balance-as-projection.md)
      # AdrTextScannerTest reads this exact repository fixture.
      return 1 ;;
    openbank-infra/gitops/components/admin-ui/*)
      # Admin UI deploy PRs only move this image pin; admin-ui builds in its own
      # workflow. Relevant again the moment a JVM test reads this directory.
      ! grep -rqE --include='*.kt' --include='*.java' 'components("[[:space:]]*,[[:space:]]*"|/)admin-ui' openbank-*/src/test 2>/dev/null
      return ;;
    openbank-infra/aws/envs/sandbox-platform/*.tf)
      # This Terraform environment has its own Platform OpenTofu workflow.
      # GitOps manifests remain relevant: JVM tests read some ConfigMaps and policies.
      return 0 ;;
    .github/workflows/Dockerfile.deploy|.github/scripts/build-golden-runtime.sh|openbank-infra/docker/golden-runtime/*)
      # The copied runtime Dockerfile and the golden runtime it FROMs are build
      # inputs for every Gradle image.
      return 1 ;;
    .github/*)
      # Measured 2026-11-04 (string-literal inventory in derive-fleet-scanning-test-modules.py):
      # no JVM test and no Gradle script names a path under .github/. Gates, check scripts,
      # labels and other workflows are validated by `CI` / `Validate manifests`, never by a
      # service build. Until this rule, every such change fell to the full-fleet fallback —
      # ~20 PR branches with 86 queued builds each, for files no service compiles against.
      # The recipe the build job executes is the exception: it runs the canary, so it stays
      # relevant. Both halves are self-tested below.
      if is_service_ci_recipe_path "$1"; then return 1; fi
      return 0 ;;
    perf/k6/owned-transaction-read.js|perf/k6/owned-transaction-read.test.cjs|\
    perf/profiles/adr-0356-owned-transaction-read.md)
      # The owned-read workload has its own offline Node test. Literal JVM readers still expand.
      return 0 ;;
    openbank-document-renderer/requirements.txt)
      # Main's Python sidecar lock remains outside the JVM lane.
      return 0 ;;
    openbank-admin-ui/*|docs/*|*/version.txt|*/CHANGELOG.md|.release-please-manifest.json|release-please-config.json)
      return 0 ;;
    .gitleaks.toml|.gitleaksignore|openbank-developer-portal/site/.well-known/*)
      # Tool-only config: the secret scanner's rules/allow-list and the static portal's
      # RFC 9116 security.txt. Measured 2026-11-09: no Gradle script, build-logic plugin,
      # service Dockerfile or JVM source names either path, and the portal is not a Gradle
      # module. A test that later reads one by literal path is still built — both selectors
      # run derive-fleet-scanning-test-modules.py --expand over every changed path.
      # Deliberately NOT here: .dockerignore (image build context), .editorconfig (ktlint
      # input), gradle/, build-logic/, settings, libs. Measured: 8 of 65 sampled full-fleet
      # PR runs (86 modules each) were caused by these two paths alone.
      return 0 ;;
    *) return 1 ;;
  esac
}

global_service_build_input_changed() {
  local changed="$1"
  local build_inputs=""
  local path
  while IFS= read -r path; do
    [ -z "$path" ] && continue
    # The shared Markdown docs are bundled by Admin UI, not used as JVM build
    # inputs. Ignore only these direct children; unknown/nested paths stay safe.
    if [[ "$path" =~ ^openbank-libs/docs/[^/]+\.md$ ]]; then continue; fi
    build_inputs="${build_inputs}${build_inputs:+$'\n'}${path}"
  done <<< "$changed"
  grep -qE '^(openbank-libs[^/]*/|gradle/|settings\.gradle\.kts|build\.gradle\.kts|gradle\.properties|build-logic/)' <<< "$build_inputs" \
    || grep -Fxq '.github/workflows/Dockerfile.deploy' <<< "$changed" \
    || grep -Fxq '.github/scripts/build-golden-runtime.sh' <<< "$changed" \
    || grep -qE '^openbank-infra/docker/golden-runtime/' <<< "$changed"
}

pact_build_modules() {
  local base prov cons
  base=$(basename "$1" .json)
  case "$base" in *-openbank-*) ;; *) return 1 ;; esac
  prov="openbank-${base##*-openbank-}"
  cons="${base%-openbank-*}"
  if [ "$cons" != "openbank-admin-ui" ]; then printf '%s\n' "$cons"; fi
  printf '%s\n' "$prov"
}

admin_ui_pact_changed() {
  grep -qE '^pacts/openbank-admin-ui-openbank-[a-z0-9-]+\.json$' <<< "$1"
}

# Deploy-pin diffs (the chore/admin-ui-deploy and chore/gitops-auto-deploy bot PRs) rewrite
# only container `image:` values in GitOps manifests. GitOps stays a conservative input because
# JVM tests read ConfigMaps and policies from it. gitops-image-pin-only.py decides structurally
# (parsed trees equal once container images are masked); everything else is relevant.
# Scope of the reader guard = what Services CI builds: Gradle modules' tests and build scripts
# plus build-logic. admin-ui tests DO read image pins, but they run in admin-ui CI, whose own
# path filter this selector does not touch. Any grep error counts as "reader present".
gitops_image_reader_present() {
  # Optional args replace the pathspecs (self-test only). Returns 0 = reader present OR error.
  local tmp rc f
  local -a specs=("$@")
  [ "${#specs[@]}" -gt 0 ] || specs=('openbank-*/src/test/**' 'openbank-*/build.gradle.kts' 'build-logic/**' ':!openbank-admin-ui/**')
  tmp=$(mktemp) || return 0
  git grep -z -lE 'openbank-infra' -- "${specs[@]}" > "$tmp" 2>/dev/null
  rc=$?   # git grep's own status: 0 match, 1 none, anything else = could not look
  if [ "$rc" -eq 1 ]; then rm -f "$tmp"; return 1; fi
  if [ "$rc" -ne 0 ]; then rm -f "$tmp"; return 0; fi
  local found=1
  while IFS= read -r -d '' f; do
    grep -qE '"image"|image:|\.image\b|"image\b' -- "$f"
    rc=$?
    if [ "$rc" -ne 1 ]; then found=0; break; fi   # 0 = mentions image, >1 = error
  done < "$tmp"
  rm -f "$tmp"
  return "$found"
}

gitops_image_reader_guard_self_test() {
  local d rc
  d=$(mktemp -d) || return 1
  (
    cd "$d" || exit 1
    g() { env -u GIT_INDEX_FILE -u GIT_DIR -u GIT_WORK_TREE GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 git "$@"; }
    g init -q -b main . && g config user.email t@example.invalid && g config user.name t || exit 1
    mkdir -p openbank-a/src/test && echo 'val p = File("../openbank-infra/gitops/a.yaml")' > openbank-a/src/test/A.kt
    g add -A && g -c commit.gpgsign=false commit -q -m a || exit 1
    export GIT_DIR="$d/.git" GIT_WORK_TREE="$d"
    unset GIT_INDEX_FILE
    ! gitops_image_reader_present || { echo "reader guard: a reader without image must read as absent" >&2; exit 1; }
    echo 'val i = m["image"]' >> openbank-a/src/test/A.kt
    g add -A && g -c commit.gpgsign=false commit -q -m b || exit 1
    gitops_image_reader_present || { echo "reader guard: an image reader must read as present" >&2; exit 1; }
    gitops_image_reader_present ':(nosuchmagic)x' || { echo "reader guard: a git grep error must read as present" >&2; exit 1; }
  )
  rc=$?
  rm -rf "$d"
  return "$rc"
}

# $1 path, $2 diff base. True only for a GitOps manifest whose change is container image pins only.
gitops_image_pin_only_change() {
  case "$1" in openbank-infra/gitops/*.yaml|openbank-infra/gitops/*.yml) ;; *) return 1 ;; esac
  gitops_image_reader_present && return 1
  python3 .github/scripts/gitops-image-pin-only.py "$2" "$1"
}

pact_build_modules_self_test() {
  ! is_inert_service_path "docs/adr/0039-ledger-as-golden-source-balance-as-projection.md" \
    || { echo "selector self-test: real ADR test fixture must remain relevant" >&2; return 1; }
  is_inert_service_path "openbank-infra/aws/envs/sandbox-platform/providers.tf" \
    || { echo "selector self-test: platform Terraform must be service-inert" >&2; return 1; }
  ! is_inert_service_path "openbank-infra/gitops/components/payments/transaction-service-msg-override.yaml" \
    || { echo "selector self-test: GitOps test input must remain relevant" >&2; return 1; }
  ! is_inert_service_path "openbank-infra/aws/envs/unknown/main.tf" \
    || { echo "selector self-test: unowned infrastructure must retain safe fallback" >&2; return 1; }
  is_inert_service_path "openbank-document-renderer/requirements.txt" \
    || { echo "selector self-test: Python renderer lock is not a JVM build input" >&2; return 1; }
  ! is_inert_service_path "openbank-document-renderer/requirements.txt.backup" \
    || { echo "selector self-test: unknown renderer sibling must retain safe fallback" >&2; return 1; }
  ! is_inert_service_path "openbank-unknown-component/requirements.txt" \
    || { echo "selector self-test: unknown component must retain safe fallback" >&2; return 1; }
  ! is_inert_service_path "openbank-document-renderer/build.gradle.kts" \
    || { echo "selector self-test: new renderer Gradle input must remain relevant" >&2; return 1; }
  ! is_inert_service_path "build.gradle.kts" \
    || { echo "selector self-test: root Gradle input must remain relevant" >&2; return 1; }
  global_service_build_input_changed "build.gradle.kts" \
    || { echo "selector self-test: root Gradle input must select the full fleet" >&2; return 1; }
  is_inert_service_path ".gitleaks.toml" \
    || { echo "selector self-test: secret-scanner config is not a JVM input" >&2; return 1; }
  is_inert_service_path "openbank-developer-portal/site/.well-known/security.txt" \
    || { echo "selector self-test: portal security.txt is not a JVM input" >&2; return 1; }
  ! is_inert_service_path ".gitleaks.toml.bak" \
    || { echo "selector self-test: an unknown root sibling must retain safe fallback" >&2; return 1; }
  ! is_inert_service_path ".dockerignore" \
    || { echo "selector self-test: .dockerignore is an image build input" >&2; return 1; }
  ! is_inert_service_path ".editorconfig" \
    || { echo "selector self-test: .editorconfig drives ktlint" >&2; return 1; }
  ! is_inert_service_path "openbank-developer-portal/Dockerfile" \
    || { echo "selector self-test: only the portal's .well-known tree is inert" >&2; return 1; }
  ! is_inert_service_path "gradle/verification-metadata.xml" \
    || { echo "selector self-test: verification metadata is never inert" >&2; return 1; }
  is_inert_service_path ".github/workflows/security-regression-test.yml" \
    || { echo "selector self-test: unrelated workflow must be inert" >&2; return 1; }
  # Under .github/, "unknown" no longer means "rebuild the fleet": the build job can only
  # execute what the recipe references, and that set is derived from the recipe itself. A
  # helper the recipe does not name cannot change any build; one it does name runs the canary.
  is_inert_service_path ".github/scripts/check-anything-new.py" \
    || { echo "selector self-test: a check script no service compiles against must be inert" >&2; return 1; }
  is_inert_service_path ".github/gates/gates.yaml" \
    || { echo "selector self-test: the gate manifest must be inert" >&2; return 1; }
  ! is_inert_service_path ".github/scripts/service-ci-steps/build-test.sh" \
    || { echo "selector self-test: a recipe helper the build job executes must stay relevant" >&2; return 1; }
  ! is_inert_service_path ".github/scripts/retry-testcontainers-ebusy.sh" \
    || { echo "selector self-test: a staged retry helper must stay relevant" >&2; return 1; }
  is_service_ci_recipe_path ".github/scripts/service-ci-steps/anything.sh" \
    || { echo "selector self-test: recipe set must be derived from the recipe's own references" >&2; return 1; }
  ! is_service_ci_recipe_path ".github/scripts/check-anything-new.py" \
    || { echo "selector self-test: the derived recipe set must not swallow .github/scripts/" >&2; return 1; }
  recipe_path_changed $'docs/x.md\n.github/scripts/service-ci-steps/build-test.sh' \
    || { echo "selector self-test: recipe change inside a file list must be detected" >&2; return 1; }
  ! recipe_path_changed $'docs/x.md\n.github/scripts/check-anything-new.py' \
    || { echo "selector self-test: a non-recipe file list must not read as a recipe change" >&2; return 1; }
  ! is_inert_service_path ".github/workflows/services-ci.yml" \
    || { echo "selector self-test: service CI recipe must remain relevant" >&2; return 1; }
  ! is_inert_service_path ".github/workflows/services-ci-pr.yml" \
    || { echo "selector self-test: generated PR lane of Services CI must remain relevant" >&2; return 1; }
  ! is_inert_service_path ".github/workflows/_service-ci-pr.yml" \
    || { echo "selector self-test: generated PR service CI recipe must remain relevant" >&2; return 1; }
  ! is_inert_service_path ".github/workflows/Dockerfile.deploy" \
    || { echo "selector self-test: canonical image recipe must remain relevant" >&2; return 1; }
  ! is_inert_service_path "openbank-infra/docker/golden-runtime/Dockerfile" \
    || { echo "selector self-test: golden runtime recipe must remain relevant" >&2; return 1; }
  global_service_build_input_changed ".github/workflows/Dockerfile.deploy" \
    || { echo "selector self-test: canonical recipe must select the full Gradle fleet" >&2; return 1; }
  global_service_build_input_changed "openbank-infra/docker/golden-runtime/Dockerfile" \
    || { echo "selector self-test: golden runtime must select the full Gradle fleet" >&2; return 1; }
  ! global_service_build_input_changed ".github/workflows/Dockerfile.deploy.backup" \
    || { echo "selector self-test: backup recipe must not fan out" >&2; return 1; }
  ! global_service_build_input_changed ".github/workflows/auto-deploy.yml" \
    || { echo "selector self-test: unrelated workflow must not fan out" >&2; return 1; }
  ! is_inert_service_path "openbank-ledger-service/src/main/kotlin/Ledger.kt" \
    || { echo "selector self-test: service source must remain relevant" >&2; return 1; }
  is_inert_service_path "openbank-libs/docs/01-overview.en.md" \
    || { echo "selector self-test: shared umbrella Markdown is not a JVM input" >&2; return 1; }
  ! is_inert_service_path "openbank-libs/docs/nested/guide.md" \
    || { echo "selector self-test: nested shared docs retain conservative handling" >&2; return 1; }
  ! is_inert_service_path "openbank-libs/docs/diagram.svg" \
    || { echo "selector self-test: non-Markdown shared docs retain conservative handling" >&2; return 1; }
  ! global_service_build_input_changed $'openbank-libs/docs/01-overview.en.md\nopenbank-libs/docs/README.md' \
    || { echo "selector self-test: shared umbrella Markdown must not fan out JVM builds" >&2; return 1; }
  global_service_build_input_changed "openbank-libs/docs/nested/guide.md" \
    || { echo "selector self-test: nested shared paths retain conservative global handling" >&2; return 1; }
  global_service_build_input_changed "openbank-libs/docs/diagram.svg" \
    || { echo "selector self-test: non-Markdown shared docs retain global handling" >&2; return 1; }
  global_service_build_input_changed "openbank-libs/src/main/kotlin/Shared.kt" \
    || { echo "selector self-test: compiled shared library source must fan out" >&2; return 1; }
  ! global_service_build_input_changed "openbank-ledger-service/src/main/resources/docs/03-api.en.md" \
    || { echo "selector self-test: packaged service docs are module-scoped, not global" >&2; return 1; }
  ! is_inert_service_path "openbank-ledger-service/src/main/resources/docs/03-api.en.md" \
    || { echo "selector self-test: packaged service docs must remain module-relevant" >&2; return 1; }
  is_inert_service_path ".github/scripts/unknown-service-build-helper.sh" \
    || { echo "selector self-test: automation the recipe never references is inert (derived recipe set, 2026-11-04)" >&2; return 1; }
  is_inert_service_path ".github/scripts/check-tofu-image-pull-through.py" \
    || { echo "selector self-test: Terraform image gate must be service-inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/check-tofu-image-pull-through-test-helper.py" \
    || { echo "selector self-test: a Terraform helper no service compiles against is inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/test-unknown-admin-ui-helper.py" \
    || { echo "selector self-test: an admin-ui helper is inert for the JVM fleet" >&2; return 1; }
  is_inert_service_path ".github/scripts/check-service-build-inputs.py" \
    || { echo "selector self-test: a build-policy script the recipe never references is inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/unknown-evidence-reconcile-helper.py" \
    || { echo "selector self-test: an evidence helper the recipe never references is inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/check-flyway-version-commit-order.py" \
    || { echo "selector self-test: Flyway order gate must be service-inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/verify-dependabot-auto-merge.py" \
    || { echo "selector self-test: Dependabot validator must be service-inert" >&2; return 1; }
  is_inert_service_path ".github/scripts/publish-admin-ui-pacts.py" \
    || { echo "selector self-test: Pact publisher must not full-fleet" >&2; return 1; }
  for admin_evidence_path in \
    .github/scripts/collect-admin-ui-test-evidence.py \
    .github/scripts/test-collect-admin-ui-test-evidence.py \
    .github/scripts/select_admin_ui_evidence_datasets.py \
    .github/scripts/select_admin_ui_evidence_datasets_test.py \
    .github/scripts/await-admin-ui-source-validation.py \
    .github/scripts/test-await-admin-ui-source-validation.py; do
    is_inert_service_path "$admin_evidence_path" \
      || { echo "selector self-test: exact Admin UI evidence path must not full-fleet: $admin_evidence_path" >&2; return 1; }
  done
  is_inert_service_path ".github/scripts/reconcile-test-evidence.py" \
    || { echo "selector self-test: evidence reconcile script must not full-fleet" >&2; return 1; }
  is_inert_service_path ".github/scripts/reconcile_test_evidence_test.py" \
    || { echo "selector self-test: evidence reconcile tests must not full-fleet" >&2; return 1; }
  is_inert_service_path ".github/scripts/check-readiness-collectors-agree.py" \
    || { echo "selector self-test: readiness collector parity gate must not full-fleet" >&2; return 1; }
  is_inert_service_path ".github/gates/workflow-write-permissions-baseline.txt" \
    || { echo "selector self-test: Pact permission baseline is service-inert" >&2; return 1; }
  [ "$(pact_build_modules pacts/openbank-admin-ui-openbank-context-service.json)" = "openbank-context-service" ] \
    || { echo "selector self-test: Admin UI Pact must select its provider only" >&2; return 1; }
  [ "$(pact_build_modules pacts/openbank-ledger-service-openbank-balance-service.json)" = $'openbank-ledger-service\nopenbank-balance-service' ] \
    || { echo "selector self-test: service Pact must select both sides" >&2; return 1; }
  if pact_build_modules pacts/invalid.json >/dev/null; then
    echo "selector self-test: malformed Pact filename must fail" >&2
    return 1
  fi
  admin_ui_pact_changed $'pacts/openbank-admin-ui-openbank-context-service.json\nopenbank-admin-ui/src/app/page.tsx' \
    || { echo "selector self-test: changed admin UI pact needs publication" >&2; return 1; }
  ! admin_ui_pact_changed 'openbank-admin-ui/src/app/page.tsx' \
    || { echo "selector self-test: UI source alone needs no publication wait" >&2; return 1; }
  gitops_image_reader_guard_self_test \
    || { echo "selector self-test: GitOps image reader guard failed" >&2; return 1; }
  ! gitops_image_pin_only_change "openbank-ledger-service/src/main/resources/application.yaml" HEAD \
    || { echo "selector self-test: only GitOps manifests can be image-pin inert" >&2; return 1; }
}
