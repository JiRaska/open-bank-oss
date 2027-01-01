#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Prepare a provider-test overlay for an already deployed provider version P.
#
# Normal verification checks out and publishes one SHA.  The exceptional repair checks out the
# deployed provider SHA (P) and takes provider TEST code from a later main SHA (F).  Two modes,
# tried in this order:
#
# 1. EQUIVALENT-TREE OVERLAY (any provider, #11597).  Allowed only when P and F are byte-identical
#    in every production build input of <service>, as decided by the SAME function the reconcile
#    uses to transfer a pact verdict (pact-version-tree-equivalent.sh, run with
#    --own-test-overlay): the rest of `<svc>/` (src/main, resources, build.gradle.kts, Dockerfile,
#    version.txt, CHANGELOG.md), every shared openbank-libs* module, build-logic, gradle/ and the
#    root build files.  Then `<svc>/src/test` — and only that subtree — is replaced wholesale by
#    F's.  The runtime under test is P's by checkout AND equal to F's by proof, so F's provider
#    states were reviewed and run on main against the very code the broker result attests to.
#    Why a whole subtree and not a file list: new @State handlers routinely arrive with new
#    seed helpers in sibling files (#11071, #11113), so a one-file allowlist cannot compile.
# 2. NAMED-FIXTURE OVERLAY. When mode 1 is refused, Ledger, Balance, Account, Party and Customer Edge may
#    replace one broker-state fixture; Transaction, Clearing, SEPA Instant and Sanctions also take
#    their named seed helper from F — the narrower overlay imports only the fixed reviewed paths below;
#    runtime stays P. Clearing and SEPA Instant may import their whole named bundle when it did
#    not yet exist in P; every other provider still requires its verification class in P. It is
#    kept because mode 1 does not subsume it: mode 1 refuses whenever ANY production input moved,
#    which the named-fixture path tolerates.
#
# Pacts, workflows, config and every path outside `<svc>/src/test` remain P in both modes.
#
# Usage:
#   prove-pact-provider-version.sh --resolve <revision>
#   prove-pact-provider-version.sh --prepare-overlay <service> <provider_sha> <fixture_sha> <main_ref>
#   prove-pact-provider-version.sh --self-test
set -euo pipefail

LEDGER_SERVICE='openbank-ledger-service'
LEDGER_FIXTURE='openbank-ledger-service/src/test/kotlin/com/openbank/ledger/contract/LedgerPactBrokerProviderVerificationTest.kt'
BALANCE_SERVICE='openbank-balance-service'
BALANCE_FIXTURE='openbank-balance-service/src/test/kotlin/com/openbank/balance/contract/BalancePactProviderVerificationTest.kt'
ACCOUNT_SERVICE='openbank-account-service'
ACCOUNT_FIXTURE='openbank-account-service/src/test/kotlin/com/openbank/account/contract/AccountEventPactProviderVerificationTest.kt'
TRANSACTION_SERVICE='openbank-transaction-service'
TRANSACTION_FIXTURE='openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/TransactionPactProviderVerificationTest.kt'
TRANSACTION_SEED='openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/PactTransactionSeed.kt'
PARTY_SERVICE='openbank-party-service'
PARTY_FIXTURE='openbank-party-service/src/test/kotlin/com/openbank/party/contract/PartyEventPactProviderVerificationTest.kt'
CLEARING_SERVICE='openbank-clearing-service'
CLEARING_FIXTURE='openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/ClearingPactBrokerProviderVerificationTest.kt'
CLEARING_SEED='openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/AgentClearingPactSeed.kt'
SEPA_INSTANT_SERVICE='openbank-sepa-instant'
SEPA_INSTANT_FIXTURE='openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/SepaInstantPactBrokerProviderVerificationTest.kt'
SEPA_INSTANT_SEED='openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/AgentSepaInstantPactSeed.kt'
SANCTIONS_SERVICE='openbank-sanctions-service'
SANCTIONS_FIXTURE='openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/SanctionsPactBrokerProviderVerificationTest.kt'
SANCTIONS_SEED='openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt'
CUSTOMER_EDGE_SERVICE='openbank-customer-edge'
CUSTOMER_EDGE_FIXTURE='openbank-customer-edge/src/test/kotlin/com/openbank/customeredge/contract/CustomerEdgeContractBrokerProviderVerificationTest.kt'

refuse() { printf 'REFUSE\t%s\n' "$1" >&2; exit 1; }
commit_exists() { git rev-parse -q --verify "$1^{commit}" >/dev/null 2>&1; }

canonical_commit() {
  local raw="$1" resolved
  resolved="$(git rev-parse -q --verify "$raw^{commit}")" \
    || refuse "revision '$raw' is not a resolvable commit"
  [[ "$resolved" =~ ^[0-9a-f]{40}$ ]] || refuse "revision '$raw' did not resolve to a full object id"
  printf '%s\n' "$resolved"
}

regular_blob_at() {
  local sha="$1" path="$2" entry mode type
  entry="$(git ls-tree "$sha" -- "$path")"
  [ -n "$entry" ] || refuse "approved fixture is missing at ${sha:0:8}"
  mode="${entry%% *}"; entry="${entry#* }"; type="${entry%% *}"
  [ "$mode" = 100644 ] && [ "$type" = blob ] \
    || refuse "approved fixture must be a regular 100644 blob at ${sha:0:8}"
}

# A missing bundle in P must not turn an existing parent symlink into a write
# through src/test into production files. Check every target before writing any.
safe_overlay_target() {
  local sha="$1" path="$2" parent="" part remaining="$2" entry
  while [ "$remaining" != "${remaining#*/}" ]; do
    part="${remaining%%/*}"; remaining="${remaining#*/}"
    parent="${parent:+$parent/}$part"
    entry="$(git ls-tree "$sha" -- "$parent")"
    if [ -n "$entry" ] && ! [[ "$entry" = '040000 tree '* ]]; then
      refuse "overlay ancestor is not a regular directory in provider: $parent"
    fi
    if [ -L "$parent" ] || { [ -e "$parent" ] && [ ! -d "$parent" ]; }; then
      refuse "overlay ancestor is not a regular directory in checkout: $parent"
    fi
  done
  if [ -L "$path" ] || { [ -e "$path" ] && [ ! -f "$path" ]; }; then
    refuse "overlay target is not a regular file in checkout: $path"
  fi
}

# The trusted equivalence function lives next to this script (the workflow copies both out of the
# trusted checkout before P replaces the workspace — P's own copy may predate --own-test-overlay).
EQUIVALENCE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pact-version-tree-equivalent.sh"

# Mode 1.  Returns 0 after overlaying, 1 (with the reason on stderr) when equivalence is refused.
# Any refusal AFTER equivalence held is fatal, never a fall-through.
overlay_equivalent_test_tree() {
  local service="$1" provider="$2" fixture="$3" verdict bad
  [ -r "$EQUIVALENCE" ] || refuse "trusted equivalence script is absent at $EQUIVALENCE"
  if ! verdict="$(bash "$EQUIVALENCE" --own-test-overlay "$service" "$provider" "$fixture")"; then
    printf 'NOT_EQUIVALENT\t%s\n' "$verdict" >&2
    return 1
  fi
  git cat-file -e "$fixture:$service/src/test" 2>/dev/null \
    || refuse "$service/src/test is absent at ${fixture:0:8}"
  # Regular files only: no symlink (could point outside the tree) and no submodule.
  bad="$(git ls-tree -r "$fixture" -- "$service/src/test" | awk '$1 != "100644" && $1 != "100755"')"
  [ -z "$bad" ] || refuse "$service/src/test at ${fixture:0:8} holds a non-regular entry: ${bad%%$'\n'*}"
  # Wholesale: delete P's test tree first so a file F removed cannot survive, then restore F's.
  rm -rf -- "$service/src/test"
  git checkout --quiet "$fixture" -- "$service/src/test"
  printf 'OVERLAY_READY\tmode=equivalent-test-tree provider=%s fixture=%s path=%s/src/test\n' \
    "$provider" "$fixture" "$service"
  printf '%s\n' "$verdict" >&2
}

prepare_overlay() {
  local service="$1" provider="$2" fixture="$3" main_ref="$4" current path
  local approved_fixtures=()
  local allow_missing_bundle=false
  [[ "$service" =~ ^openbank-[a-z0-9-]+$ ]] || refuse "service '$service' is not an openbank-* module name"
  case "$service" in
    "$LEDGER_SERVICE") approved_fixtures=("$LEDGER_FIXTURE") ;;
    "$BALANCE_SERVICE") approved_fixtures=("$BALANCE_FIXTURE") ;;
    "$ACCOUNT_SERVICE") approved_fixtures=("$ACCOUNT_FIXTURE") ;;
    "$TRANSACTION_SERVICE") approved_fixtures=("$TRANSACTION_FIXTURE" "$TRANSACTION_SEED") ;;
    "$PARTY_SERVICE") approved_fixtures=("$PARTY_FIXTURE") ;;
    "$CLEARING_SERVICE") approved_fixtures=("$CLEARING_FIXTURE" "$CLEARING_SEED"); allow_missing_bundle=true ;;
    "$SEPA_INSTANT_SERVICE") approved_fixtures=("$SEPA_INSTANT_FIXTURE" "$SEPA_INSTANT_SEED"); allow_missing_bundle=true ;;
    "$SANCTIONS_SERVICE") approved_fixtures=("$SANCTIONS_FIXTURE" "$SANCTIONS_SEED") ;;
    "$CUSTOMER_EDGE_SERVICE") approved_fixtures=("$CUSTOMER_EDGE_FIXTURE") ;;
  esac
  [ "$provider" = "$(canonical_commit "$provider")" ] \
    || refuse "provider version must be a canonical 40-character SHA"
  [ "$fixture" = "$(canonical_commit "$fixture")" ] \
    || refuse "fixture version must be a canonical 40-character SHA"
  commit_exists "$main_ref" || refuse "main ref is not a commit"
  git merge-base --is-ancestor "$provider" "$main_ref" \
    || refuse "provider version is not an ancestor of main"
  git merge-base --is-ancestor "$fixture" "$main_ref" \
    || refuse "fixture version is not an ancestor of main"
  git merge-base --is-ancestor "$provider" "$fixture" \
    || refuse "provider version is not an ancestor of fixture version"
  current="$(git rev-parse HEAD)"
  [ "$current" = "$provider" ] \
    || refuse "checkout ${current:0:8} is not provider version ${provider:0:8}; refusing to attest different runtime"

  overlay_equivalent_test_tree "$service" "$provider" "$fixture" && return 0
  [ "${#approved_fixtures[@]}" -gt 0 ] \
    || refuse "$service is not byte-identical in its production build inputs at ${provider:0:8} and ${fixture:0:8} (see NOT_EQUIVALENT above), and no fixture overlay is approved for it"
  # All paths are fixed above, never supplied by a workflow input or by F. Only Clearing and
  # SEPA Instant may have their complete named bundle absent from P; other services retain
  # the requirement that their provider verification class already exists there. A named seed
  # helper may be new in F for any approved bundle.
  [ "$allow_missing_bundle" = true ] || regular_blob_at "$provider" "${approved_fixtures[0]}"
  for path in "${approved_fixtures[@]}"; do
    regular_blob_at "$fixture" "$path"
    if [ -n "$(git ls-tree "$provider" -- "$path")" ]; then
      regular_blob_at "$provider" "$path"
    fi
    safe_overlay_target "$provider" "$path"
  done
  # Validate the entire fixed bundle before importing any blob. Nothing from src/main,
  # pacts, build configuration or sibling tests is imported, even when P and F differ.
  for path in "${approved_fixtures[@]}"; do
    mkdir -p -- "$(dirname "$path")"
    git show "$fixture:$path" > "$path"
    printf 'OVERLAY_READY\tmode=named-fixture provider=%s fixture=%s path=%s\n' \
      "$provider" "$fixture" "$path"
  done
}

selftest() {
  local script repo_root tmp provider fixture side symlink missing bad_seed missing_seed fail=0 runtime_before balance_runtime_before pacts_before libs_before workflow_before
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES
  script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN
  (
    set -e
    cd "$tmp"
    git init -q -b main
    git config user.email selftest@example.invalid
    git config user.name selftest
    git config commit.gpgsign false
    mkdir -p "$(dirname "$LEDGER_FIXTURE")" "$(dirname "$BALANCE_FIXTURE")" "$(dirname "$ACCOUNT_FIXTURE")" "$(dirname "$TRANSACTION_FIXTURE")" "$(dirname "$PARTY_FIXTURE")" "$(dirname "$CUSTOMER_EDGE_FIXTURE")" openbank-customer-edge/src/main \
      openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract \
      openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract \
      openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract \
      openbank-balance-service/src/main openbank-ledger-service/src/main/resources \
      openbank-clearing-service/src/main openbank-sepa-instant/src/main openbank-sanctions-service/src/main \
      openbank-libs-domain/src/main pacts .github/workflows config
    printf 'old fixture\n' > "$LEDGER_FIXTURE"
    printf 'old balance fixture\n' > "$BALANCE_FIXTURE"
    printf 'old account fixture\n' > "$ACCOUNT_FIXTURE"
    printf 'old transaction fixture\n' > "$TRANSACTION_FIXTURE"
    printf 'old party fixture\n' > "$PARTY_FIXTURE"
    printf 'old edge fixture\n' > "$CUSTOMER_EDGE_FIXTURE"
    printf 'edge runtime P\n' > openbank-customer-edge/src/main/Edge.kt
    printf 'old sanctions fixture\n' > openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/SanctionsPactBrokerProviderVerificationTest.kt
    printf 'old sanctions seed\n' > openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt
    printf 'provider runtime P\n' > openbank-ledger-service/src/main/Ledger.kt
    printf 'balance runtime P\n' > openbank-balance-service/src/main/Balance.kt
    printf 'clearing runtime P\n' > openbank-clearing-service/src/main/Clearing.kt
    printf 'sepa runtime P\n' > openbank-sepa-instant/src/main/SepaInstant.kt
    printf 'sanctions runtime P\n' > openbank-sanctions-service/src/main/Sanctions.kt
    printf 'provider config P\n' > openbank-ledger-service/src/main/resources/application.yaml
    printf 'libs P\n' > openbank-libs-domain/src/main/Domain.kt
    printf 'pact P\n' > pacts/openbank-finrep-service-openbank-ledger-service.json
    printf 'workflow P\n' > .github/workflows/provider.yml
    printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n' \
      > .github/workflows/auto-deploy.yml
    printf 'config P\n' > config/detekt.yml
    printf 'plugins {}\n' > openbank-ledger-service/build.gradle.kts
    git add openbank-customer-edge openbank-ledger-service openbank-balance-service openbank-account-service openbank-transaction-service openbank-party-service openbank-clearing-service openbank-sepa-instant openbank-sanctions-service openbank-libs-domain pacts .github config
    git commit -qm provider
  ) || { echo 'selftest FAIL: fixture setup failed' >&2; return 1; }
  provider="$(git -C "$tmp" rev-parse HEAD)"
  runtime_before="$(git -C "$tmp" show "$provider:openbank-ledger-service/src/main/Ledger.kt")"
  balance_runtime_before="$(git -C "$tmp" show "$provider:openbank-balance-service/src/main/Balance.kt")"
  pacts_before="$(git -C "$tmp" show "$provider:pacts/openbank-finrep-service-openbank-ledger-service.json")"
  libs_before="$(git -C "$tmp" show "$provider:openbank-libs-domain/src/main/Domain.kt")"
  workflow_before="$(git -C "$tmp" show "$provider:.github/workflows/provider.yml")"
  (
    cd "$tmp"
    printf 'approved fixture F\n' > "$LEDGER_FIXTURE"
    printf 'approved balance fixture F\n' > "$BALANCE_FIXTURE"
    printf 'approved account fixture F\n' > "$ACCOUNT_FIXTURE"
    printf 'approved transaction fixture F\n' > "$TRANSACTION_FIXTURE"
    printf 'approved party fixture F\n' > "$PARTY_FIXTURE"
    printf 'approved edge fixture F\n' > "$CUSTOMER_EDGE_FIXTURE"
    printf 'edge sibling F must not enter P\n' > "$(dirname "$CUSTOMER_EDGE_FIXTURE")/Sibling.kt"
    printf 'edge runtime F must not enter P\n' > openbank-customer-edge/src/main/Edge.kt
    printf 'new transaction seed F\n' > "$TRANSACTION_SEED"
    printf 'new clearing fixture F\n' > openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/ClearingPactBrokerProviderVerificationTest.kt
    printf 'new clearing seed F\n' > openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/AgentClearingPactSeed.kt
    printf 'new sepa fixture F\n' > openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/SepaInstantPactBrokerProviderVerificationTest.kt
    printf 'new sepa seed F\n' > openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/AgentSepaInstantPactSeed.kt
    printf 'approved sanctions fixture F\n' > openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/SanctionsPactBrokerProviderVerificationTest.kt
    printf 'approved sanctions seed F\n' > openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt
    printf 'runtime F must not enter P\n' > openbank-ledger-service/src/main/Ledger.kt
    printf 'balance runtime F must not enter P\n' > openbank-balance-service/src/main/Balance.kt
    printf 'clearing runtime F must not enter P\n' > openbank-clearing-service/src/main/Clearing.kt
    printf 'sepa runtime F must not enter P\n' > openbank-sepa-instant/src/main/SepaInstant.kt
    printf 'sanctions runtime F must not enter P\n' > openbank-sanctions-service/src/main/Sanctions.kt
    printf 'pact F must not enter P\n' > pacts/openbank-finrep-service-openbank-ledger-service.json
    printf 'libs F must not enter P\n' > openbank-libs-domain/src/main/Domain.kt
    printf 'workflow F must not enter P\n' > .github/workflows/provider.yml
    printf 'config F must not enter P\n' > config/detekt.yml
    git add openbank-customer-edge openbank-ledger-service openbank-balance-service openbank-account-service openbank-transaction-service openbank-party-service openbank-clearing-service openbank-sepa-instant openbank-sanctions-service openbank-libs-domain pacts .github config
    git commit -qm fixture
  )
  fixture="$(git -C "$tmp" rev-parse HEAD)"
  git -C "$tmp" branch side "$provider"
  (
    cd "$tmp" && git checkout -q side
    printf 'side fixture\n' > "$LEDGER_FIXTURE"
    git add "$LEDGER_FIXTURE" && git commit -qm side
  )
  side="$(git -C "$tmp" rev-parse HEAD)"
  git -C "$tmp" checkout -q main
  rm "$tmp/$LEDGER_FIXTURE"
  ln -s /tmp/not-a-fixture "$tmp/$LEDGER_FIXTURE"
  git -C "$tmp" add -A "$LEDGER_FIXTURE"
  git -C "$tmp" commit -qm symlink
  symlink="$(git -C "$tmp" rev-parse HEAD)"
  rm "$tmp/$LEDGER_FIXTURE"
  git -C "$tmp" add -u "$LEDGER_FIXTURE"
  git -C "$tmp" commit -qm missing
  missing="$(git -C "$tmp" rev-parse HEAD)"
  rm "$tmp/$TRANSACTION_SEED"
  ln -s /tmp/not-a-fixture "$tmp/$TRANSACTION_SEED"
  rm "$tmp/$PARTY_FIXTURE"
  ln -s /tmp/not-a-fixture "$tmp/$PARTY_FIXTURE"
  rm "$tmp/$CUSTOMER_EDGE_FIXTURE"
  ln -s /tmp/not-a-fixture "$tmp/$CUSTOMER_EDGE_FIXTURE"
  rm "$tmp/openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt"
  ln -s /tmp/not-a-fixture "$tmp/openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt"
  git -C "$tmp" add "$TRANSACTION_SEED" "$PARTY_FIXTURE" "$CUSTOMER_EDGE_FIXTURE" openbank-sanctions-service
  git -C "$tmp" commit -qm bad-seed
  bad_seed="$(git -C "$tmp" rev-parse HEAD)"
  rm "$tmp/$TRANSACTION_SEED"
  rm "$tmp/$PARTY_FIXTURE"
  rm "$tmp/$CUSTOMER_EDGE_FIXTURE"
  rm "$tmp/openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt"
  git -C "$tmp" add "$TRANSACTION_SEED" "$PARTY_FIXTURE" "$CUSTOMER_EDGE_FIXTURE" openbank-sanctions-service
  git -C "$tmp" commit -qm missing-seed
  missing_seed="$(git -C "$tmp" rev-parse HEAD)"
  git -C "$tmp" checkout -q "$provider"

  expect() {
    local label="$1" want="$2"; shift 2
    local out rc
    if out="$(cd "$tmp" && bash "$script" "$@" 2>&1)"; then rc=0; else rc=$?; fi
    if [ "$want" = pass ] && [ "$rc" -ne 0 ]; then echo "selftest FAIL: $label: $out" >&2; fail=1; fi
    if [ "$want" = fail ] && [ "$rc" -eq 0 ]; then echo "selftest FAIL: $label unexpectedly passed" >&2; fail=1; fi
  }
  expect 'approved Ledger overlay' pass --prepare-overlay "$LEDGER_SERVICE" "$provider" "$fixture" main
  [ "$(<"$tmp/$LEDGER_FIXTURE")" = 'approved fixture F' ] \
    || { echo 'selftest FAIL: approved fixture not overlaid' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'approved Balance overlay' pass --prepare-overlay "$BALANCE_SERVICE" "$provider" "$fixture" main
  [ "$(<"$tmp/$BALANCE_FIXTURE")" = 'approved balance fixture F' ] \
    || { echo 'selftest FAIL: approved balance fixture not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/$LEDGER_FIXTURE")" = 'old fixture' ] \
    || { echo 'selftest FAIL: Balance overlay modified Ledger fixture' >&2; fail=1; }
  [ "$(<"$tmp/openbank-balance-service/src/main/Balance.kt")" = "$balance_runtime_before" ] \
    || { echo 'selftest FAIL: Balance runtime from F entered P' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'approved Ledger overlay' pass --prepare-overlay "$LEDGER_SERVICE" "$provider" "$fixture" main
  [ "$(<"$tmp/openbank-ledger-service/src/main/Ledger.kt")" = "$runtime_before" ] \
    || { echo 'selftest FAIL: runtime from F entered P' >&2; fail=1; }
  [ "$(<"$tmp/pacts/openbank-finrep-service-openbank-ledger-service.json")" = "$pacts_before" ] \
    || { echo 'selftest FAIL: pacts from F entered P' >&2; fail=1; }
  [ "$(<"$tmp/openbank-libs-domain/src/main/Domain.kt")" = "$libs_before" ] \
    || { echo 'selftest FAIL: libs from F entered P' >&2; fail=1; }
  [ "$(<"$tmp/.github/workflows/provider.yml")" = "$workflow_before" ] \
    || { echo 'selftest FAIL: workflow from F entered P' >&2; fail=1; }
  git -C "$tmp" checkout -q "$provider"
  git -C "$tmp" checkout -f -q "$provider"
  expect 'approved Account fixture' pass --prepare-overlay "$ACCOUNT_SERVICE" "$provider" "$fixture" main
  [ "$(git -C "$tmp" diff --name-only)" = "$ACCOUNT_FIXTURE" ] \
    || { echo 'selftest FAIL: Account overlay changed paths outside its fixture' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'approved Party fixture' pass --prepare-overlay "$PARTY_SERVICE" "$provider" "$fixture" main
  [ "$(<"$tmp/$PARTY_FIXTURE")" = 'approved party fixture F' ] \
    || { echo 'selftest FAIL: Party fixture not overlaid' >&2; fail=1; }
  [ "$(git -C "$tmp" diff --name-only)" = "$PARTY_FIXTURE" ] \
    || { echo 'selftest FAIL: Party overlay changed paths outside its fixture' >&2; fail=1; }
  [ "$(git -C "$tmp" rev-parse HEAD)" = "$provider" ] \
    || { echo 'selftest FAIL: Party overlay moved provider HEAD' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'symlink Party fixture is denied' fail --prepare-overlay "$PARTY_SERVICE" "$provider" "$bad_seed" main
  expect 'missing Party fixture is denied' fail --prepare-overlay "$PARTY_SERVICE" "$provider" "$missing_seed" main
  [ -z "$(git -C "$tmp" diff --name-only)$(git -C "$tmp" ls-files --others --exclude-standard)" ] \
    || { echo 'selftest FAIL: refused Party overlay changed provider tree' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'new Clearing fixture and seed bundle' pass --prepare-overlay openbank-clearing-service "$provider" "$fixture" main
  [ "$(<"$tmp/openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/ClearingPactBrokerProviderVerificationTest.kt")" = 'new clearing fixture F' ] \
    || { echo 'selftest FAIL: new Clearing fixture not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/AgentClearingPactSeed.kt")" = 'new clearing seed F' ] \
    || { echo 'selftest FAIL: new Clearing seed not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-clearing-service/src/main/Clearing.kt")" = 'clearing runtime P' ] \
    || { echo 'selftest FAIL: Clearing runtime from F entered P' >&2; fail=1; }
  [ "$(git -C "$tmp" ls-files --others --exclude-standard)" = $'openbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/AgentClearingPactSeed.kt\nopenbank-clearing-service/src/test/kotlin/com/openbank/clearing/contract/ClearingPactBrokerProviderVerificationTest.kt' ] \
    || { echo 'selftest FAIL: Clearing overlay added paths outside its named bundle' >&2; fail=1; }
  [ -z "$(git -C "$tmp" diff --name-only)" ] \
    || { echo 'selftest FAIL: Clearing overlay changed tracked provider paths' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  git -C "$tmp" clean -fdq openbank-clearing-service/src/test
  expect 'new SEPA Instant fixture and seed bundle' pass --prepare-overlay openbank-sepa-instant "$provider" "$fixture" main
  [ "$(<"$tmp/openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/SepaInstantPactBrokerProviderVerificationTest.kt")" = 'new sepa fixture F' ] \
    || { echo 'selftest FAIL: new SEPA Instant fixture not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/AgentSepaInstantPactSeed.kt")" = 'new sepa seed F' ] \
    || { echo 'selftest FAIL: new SEPA Instant seed not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-sepa-instant/src/main/SepaInstant.kt")" = 'sepa runtime P' ] \
    || { echo 'selftest FAIL: SEPA Instant runtime from F entered P' >&2; fail=1; }
  [ "$(git -C "$tmp" ls-files --others --exclude-standard)" = $'openbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/AgentSepaInstantPactSeed.kt\nopenbank-sepa-instant/src/test/kotlin/com/openbank/sepainstant/contract/SepaInstantPactBrokerProviderVerificationTest.kt' ] \
    || { echo 'selftest FAIL: SEPA Instant overlay added paths outside its named bundle' >&2; fail=1; }
  [ -z "$(git -C "$tmp" diff --name-only)" ] \
    || { echo 'selftest FAIL: SEPA Instant overlay changed tracked provider paths' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  git -C "$tmp" clean -fdq openbank-sepa-instant/src/test
  expect 'approved Sanctions fixture and seed bundle' pass --prepare-overlay openbank-sanctions-service "$provider" "$fixture" main
  [ "$(<"$tmp/openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/SanctionsPactBrokerProviderVerificationTest.kt")" = 'approved sanctions fixture F' ] \
    || { echo 'selftest FAIL: Sanctions fixture not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt")" = 'approved sanctions seed F' ] \
    || { echo 'selftest FAIL: Sanctions seed not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-sanctions-service/src/main/Sanctions.kt")" = 'sanctions runtime P' ] \
    || { echo 'selftest FAIL: Sanctions runtime from F entered P' >&2; fail=1; }
  [ "$(git -C "$tmp" diff --name-only)" = $'openbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/AgentSanctionsPactSeed.kt\nopenbank-sanctions-service/src/test/kotlin/com/openbank/sanctions/contract/SanctionsPactBrokerProviderVerificationTest.kt' ] \
    || { echo 'selftest FAIL: Sanctions overlay changed paths outside its named bundle' >&2; fail=1; }
  [ "$(git -C "$tmp" rev-parse HEAD)" = "$provider" ] \
    || { echo 'selftest FAIL: Sanctions overlay moved provider HEAD' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'approved Transaction bundle' pass --prepare-overlay "$TRANSACTION_SERVICE" "$provider" "$fixture" main
  [ "$(git -C "$tmp" diff --name-only)" = "$TRANSACTION_FIXTURE" ] \
    || { echo 'selftest FAIL: Transaction overlay changed tracked paths outside its fixture' >&2; fail=1; }
  [ "$(<"$tmp/$TRANSACTION_SEED")" = 'new transaction seed F' ] \
    || { echo 'selftest FAIL: new named transaction seed missing' >&2; fail=1; }
  [ "$(git -C "$tmp" ls-files --others --exclude-standard)" = "$TRANSACTION_SEED" ] \
    || { echo 'selftest FAIL: Transaction overlay added paths outside its named seed' >&2; fail=1; }
  [ "$(git -C "$tmp" rev-parse HEAD)" = "$provider" ] \
    || { echo 'selftest FAIL: Transaction overlay moved provider HEAD' >&2; fail=1; }
  rm "$tmp/$TRANSACTION_SEED"
  git -C "$tmp" checkout -f -q "$provider"
  expect 'symlink Transaction seed is denied before any import' fail --prepare-overlay "$TRANSACTION_SERVICE" "$provider" "$bad_seed" main
  expect 'missing Transaction seed is denied before any import' fail --prepare-overlay "$TRANSACTION_SERVICE" "$provider" "$missing_seed" main
  [ -z "$(git -C "$tmp" diff --name-only)$(git -C "$tmp" ls-files --others --exclude-standard)" ] \
    || { echo 'selftest FAIL: refused Transaction bundle imported a partial fixture' >&2; fail=1; }
  expect 'symlink Sanctions seed is denied before any import' fail --prepare-overlay openbank-sanctions-service "$provider" "$bad_seed" main
  expect 'missing Sanctions seed is denied before any import' fail --prepare-overlay openbank-sanctions-service "$provider" "$missing_seed" main
  [ -z "$(git -C "$tmp" diff --name-only)$(git -C "$tmp" ls-files --others --exclude-standard)" ] \
    || { echo 'selftest FAIL: refused Sanctions bundle imported a partial fixture' >&2; fail=1; }
  expect 'approved Customer Edge fixture' pass --prepare-overlay "$CUSTOMER_EDGE_SERVICE" "$provider" "$fixture" main
  [ "$(<"$tmp/$CUSTOMER_EDGE_FIXTURE")" = 'approved edge fixture F' ] \
    || { echo 'selftest FAIL: Customer Edge fixture not overlaid' >&2; fail=1; }
  [ "$(<"$tmp/openbank-customer-edge/src/main/Edge.kt")" = 'edge runtime P' ] \
    || { echo 'selftest FAIL: Customer Edge runtime from F entered P' >&2; fail=1; }
  [ "$(git -C "$tmp" diff --name-only)$(git -C "$tmp" ls-files --others --exclude-standard)" = "$CUSTOMER_EDGE_FIXTURE" ] \
    || { echo 'selftest FAIL: Customer Edge overlay changed paths outside its fixture' >&2; fail=1; }
  [ "$(git -C "$tmp" rev-parse HEAD)" = "$provider" ] \
    || { echo 'selftest FAIL: Customer Edge overlay moved provider HEAD' >&2; fail=1; }
  git -C "$tmp" checkout -f -q "$provider"
  expect 'symlink Customer Edge fixture is denied' fail --prepare-overlay "$CUSTOMER_EDGE_SERVICE" "$provider" "$bad_seed" main
  expect 'missing Customer Edge fixture is denied' fail --prepare-overlay "$CUSTOMER_EDGE_SERVICE" "$provider" "$missing_seed" main
  [ -z "$(git -C "$tmp" diff --name-only)$(git -C "$tmp" ls-files --others --exclude-standard)" ] \
    || { echo 'selftest FAIL: refused Customer Edge fixture was partially imported' >&2; fail=1; }
  expect 'other provider is denied' fail --prepare-overlay openbank-swift-service "$provider" "$fixture" main
  expect 'fixture off main is denied' fail --prepare-overlay "$LEDGER_SERVICE" "$provider" "$side" main
  expect 'reversed ancestry is denied' fail --prepare-overlay "$LEDGER_SERVICE" "$fixture" "$provider" main
  expect 'symlink fixture is denied' fail --prepare-overlay "$LEDGER_SERVICE" "$provider" "$symlink" main
  expect 'missing fixture is denied' fail --prepare-overlay "$LEDGER_SERVICE" "$provider" "$missing" main
  expect_resolve() { local raw="$1" want="$2" out; out="$(cd "$tmp" && bash "$script" --resolve "$raw")" || { fail=1; return; }; [ "$out" = "$want" ] || fail=1; }
  expect_resolve "${provider:0:8}" "$provider"
  expect_resolve main "$missing_seed"
  # ── mode 1, generic equivalent-tree overlay (#11597), on its own repo ─────────────────
  # Linear history; each refusal case uses its IMMEDIATE predecessor as P so it isolates one
  # changed input (chaining back to the first commit would refuse for an earlier reason).
  local g="$tmp/generic" D=openbank-demo-service gp gf gm gl gv gs
  mkdir -p "$g"
  (
    set -e
    cd "$g"
    git init -q -b main
    git config user.email selftest@example.invalid
    git config user.name selftest
    git config commit.gpgsign false
    mkdir -p "$D/src/main" "$D/src/test" openbank-libs-domain/src/main build-logic docs .github/workflows
    printf 'implementation(project(":openbank-libs-domain"))\n' > "$D/build.gradle.kts"
    printf 'runtime P\n' > "$D/src/main/A.kt"
    printf 'old\n' > "$D/src/test/Old.kt"
    printf 'keep P\n' > "$D/src/test/Keep.kt"
    printf '1.0.0\n' > "$D/version.txt"
    printf 'x\n' > openbank-libs-domain/build.gradle.kts
    printf 'libs\n' > openbank-libs-domain/src/main/D.kt
    printf 'x\n' > build-logic/build.gradle.kts
    printf 'x\n' > settings.gradle.kts
    printf 'x\n' > docs/a.md
    printf 'env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n' \
      > .github/workflows/auto-deploy.yml
    git add -A && git commit -qm P
  ) || { echo 'selftest FAIL: generic fixture setup failed' >&2; return 1; }
  gp="$(git -C "$g" rev-parse HEAD)"
  _gcommit() { ( cd "$g" && "$@" && git add -A && git commit -qm step ) >/dev/null && git -C "$g" rev-parse HEAD; }
  gf="$(_gcommit sh -c "printf 'keep F\n' > $D/src/test/Keep.kt; printf 'new\n' > $D/src/test/New.kt; rm $D/src/test/Old.kt; printf 'y\n' > docs/a.md")"
  gm="$(_gcommit sh -c "printf 'runtime F\n' > $D/src/main/A.kt")"
  gl="$(_gcommit sh -c "printf 'libs F\n' > openbank-libs-domain/src/main/D.kt")"
  gv="$(_gcommit sh -c "printf '1.0.1\n' > $D/version.txt")"
  gs="$(_gcommit sh -c "ln -s /etc/passwd $D/src/test/Link.kt")"
  gexpect() { # <label> <pass|fail> <provider> <fixture>
    local out rc
    git -C "$g" checkout -f -q "$3" && git -C "$g" clean -fdq
    if out="$(cd "$g" && bash "$script" --prepare-overlay "$D" "$3" "$4" main 2>&1)"; then rc=0; else rc=$?; fi
    if [ "$2" = pass ] && [ "$rc" -ne 0 ]; then echo "selftest FAIL: $1: $out" >&2; fail=1; fi
    if [ "$2" = fail ] && [ "$rc" -eq 0 ]; then echo "selftest FAIL: $1 unexpectedly passed" >&2; fail=1; fi
  }
  # KNOWN-POSITIVE: P and F differ only in src/test (+ docs) => allowed, whole test tree is F's.
  gexpect 'generic: test-only difference is overlaid' pass "$gp" "$gf"
  [ "$(<"$g/$D/src/test/Keep.kt")" = 'keep F' ] || { echo 'selftest FAIL: changed test file not taken from F' >&2; fail=1; }
  [ -f "$g/$D/src/test/New.kt" ] || { echo 'selftest FAIL: test file added in F not overlaid' >&2; fail=1; }
  [ ! -e "$g/$D/src/test/Old.kt" ] || { echo 'selftest FAIL: test file deleted in F survived' >&2; fail=1; }
  [ "$(<"$g/$D/src/main/A.kt")" = 'runtime P' ] || { echo 'selftest FAIL: runtime changed by overlay' >&2; fail=1; }
  [ "$(<"$g/docs/a.md")" = 'x' ] || { echo 'selftest FAIL: non-test path from F entered P' >&2; fail=1; }
  # KNOWN-NEGATIVES: each production input refuses.
  gexpect 'generic: src/main difference is refused' fail "$gf" "$gm"
  gexpect 'generic: shared libs difference is refused' fail "$gm" "$gl"
  gexpect 'generic: version.txt difference is refused' fail "$gl" "$gv"
  gexpect 'generic: symlink in F test tree is refused' fail "$gv" "$gs"
  gexpect 'generic: reversed ancestry is refused' fail "$gf" "$gp"

  if ! python3 - "$repo_root" <<'PYTHON'
from pathlib import Path
import sys
import yaml

root = Path(sys.argv[1]) / ".github/workflows"
helpers = (
    "prove-pact-provider-version.sh",
    "pact-version-tree-equivalent.sh",
    "service-ci-pact-modules.sh",
    "runtime_resource_inputs.py",
    "library_dependency_graph.py",
)
for filename in ("_service-ci-contract.yml", "_service-ci-push-lane.yml"):
    steps = yaml.safe_load((root / filename).read_text())["jobs"]["contract"]["steps"]
    checkout = any(step.get("with", {}).get("path") == "provider-proof-source" for step in steps)
    commands = "\n".join(step.get("run", "") for step in steps)
    if (not checkout
            or any(f"cp provider-proof-source/.github/scripts/{helper}" not in commands for helper in helpers)
            or '"$RUNNER_TEMP/prove-pact-provider-version.sh"' not in commands
            or "bash .github/scripts/prove-pact-provider-version.sh --prepare-overlay" in commands):
        sys.exit(f"{filename}: workflow does not preserve a trusted proof runner outside the P checkout")
PYTHON
  then
    fail=1
  fi
  # Behavioural: run the real provider step with a stub gradlew and require the consumer
  # filter to reach the forwarded-property allowlist (grep-only wiring checks passed while inert).
  (cd "$repo_root" && python3 -m unittest discover -s .github/scripts/tests -p test_service_ci_provider_task_discovery.py -k test_scoped_consumer_filter_reaches_test_jvm) \
    >/dev/null 2>&1 || { echo 'selftest FAIL: targeted consumer filter does not reach the pact test JVM' >&2; fail=1; }
  [ "$fail" -eq 0 ] && echo 'selftest OK: equivalent-tree overlay takes F test tree wholesale (changed/added/deleted) and only it; src/main, libs, version.txt, symlink and reversed ancestry refuse; Named Ledger, Balance, Account, Transaction, Party, Clearing, SEPA Instant, Sanctions and Customer Edge fixture fallbacks preserve P runtime, pacts, libs and workflow; wrong provider, ancestry, symlink and missing fixture reject; short SHA/ref canonicalize; trusted runner + equivalence stay outside P; optional consumer filter reaches pact-jvm.'
  return "$fail"
}

case "${1:-}" in
  --self-test) selftest ;;
  --resolve) [ "$#" -eq 2 ] || refuse "usage: $0 --resolve <revision>"; canonical_commit "$2" ;;
  --prepare-overlay) [ "$#" -eq 5 ] || refuse "usage: $0 --prepare-overlay <service> <provider_sha> <fixture_sha> <main_ref>"; prepare_overlay "$2" "$3" "$4" "$5" ;;
  *) refuse "usage: $0 --resolve|--prepare-overlay|--self-test" ;;
esac
