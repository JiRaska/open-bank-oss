#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# Unit test for classify-can-i-deploy-block.sh (issue #2549). Pure bash, no network, no
# Gradle — runs on every PR touching either file (ci.yml / rules.yaml: deploy_reconcile).
#
# Every case below was run against the classifier BEFORE the classifier was written the way
# it is now: with the REGRESSION check ordered AFTER the 404 probe (the obvious ordering),
# case 5 returns PENDING_BUILD and this test goes red. That ordering is precisely the bug
# that would silence a real contract regression as "still building", so the test that
# catches it is the point of the file.
#
# Cases 8-13 (#3454) are the second load-bearing group. Case 13 is a DRIFT test rather than
# a classification one: it drives resolve-can-i-deploy-selector.sh over the same input
# cross-product and asserts NOT_ASKED fires on exactly the inputs where that script REFUSEs.
# Nothing else forces the two files to agree, and a REFUSE with no matching class is how
# every refusal came to print as "[UNKNOWN] — no classification recorded".
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLASSIFY="${SCRIPT_DIR}/classify-can-i-deploy-block.sh"
RESOLVE="${SCRIPT_DIR}/resolve-can-i-deploy-selector.sh"

fails=0
check() {
  local name="$1" want="$2" present="$3" out="$4" event="${5:-}"
  local got
  # COUNTERPART_STATE is pinned to `none` here so a leaked environment variable cannot
  # decide a case; the #3223 cases below set it explicitly via check_cp.
  got="$(PACT_VERSION_PRESENT="$present" EVENT_NAME="$event" COUNTERPART_STATE=none \
    bash "$CLASSIFY" openbank-demo-service <<< "$out" | cut -f1)"
  if [ "$got" = "$want" ]; then
    echo "  ok   ${name} → ${got}"
  else
    echo "  FAIL ${name}: want ${want}, got ${got}"
    fails=$((fails + 1))
  fi
}

# Representative pact-broker CLI output fragments.
NO_VERIFIED_PACT="Computer says no ¯\\_(ツ)_/¯

There is no verified pact between version abc123 of openbank-demo-service and the version of openbank-ledger-service currently deployed to sandbox"

VERIFICATION_FAILED="Computer says no ¯\\_(ツ)_/¯

CONSUMER            | C.VERSION | PROVIDER           | P.VERSION | SUCCESS?
openbank-demo-servi | abc123    | openbank-ledger-se | def456    | false

The verification for the pact between openbank-demo-service and openbank-ledger-service failed"

echo "classify-can-i-deploy-block.sh"

# 1. The #2549 case: a fleet sweep's build has not published anything for this sha yet.
check "404 on the version + generic block" PENDING_BUILD no "$NO_VERIFIED_PACT"

# 2. Version published, counterpart simply has not verified it yet (minutes, self-clearing).
check "version present + unverified pair" UNVERIFIED yes "$NO_VERIFIED_PACT"

# 3. A real regression with the version present — the class that never self-clears.
check "version present + failed verification" REGRESSION yes "$VERIFICATION_FAILED"

# 4. Broker probe itself failed: must NOT borrow PENDING_BUILD's reassurance.
check "unprobeable broker" UNKNOWN unknown "$NO_VERIFIED_PACT"

# 5. THE ORDERING TEST. `--latest main` can resolve to an OLDER version carrying a failed
#    verification while the sha under test has published nothing (404). A classifier that
#    checks the 404 first labels this PENDING_BUILD and silences a live regression forever.
check "404 on the sha BUT latest-main verification failed" REGRESSION no "$VERIFICATION_FAILED"

# 6. Version present, blocked, but no recognised explanation — must not be guessed at.
check "version present + unrecognised output" UNKNOWN yes "Computer says no ¯\\_(ツ)_/¯"

# `absent` must NOT read as a probe failure: the probe worked, the pacticipant does not exist.
# Different remedy — a contract, not a retry — so it needs its own label, and UNKNOWN's text
# ("could not probe the broker") would describe an outage that never happened.
check "pacticipant absent" NO_CONTRACTS absent "no versions for openbank-demo-service"

# ── issue #3454: the REFUSE record carried no class, so every refusal read as UNKNOWN ────
# 8. THE POINT OF THIS ADDITION. On (no version + workflow_dispatch) the selector REFUSEs,
#    so can-i-deploy never runs and there is no verdict. Measured on run 30765380309, a
#    fleet dispatch of e4821ef6: 54 of 54 services refused and all 54 printed
#    "[UNKNOWN] — no classification recorded for this service (issue #1420)".
check "dispatch + no version → NOT_ASKED" NOT_ASKED no "" workflow_dispatch

# 9. THE LABEL THIS MUST NOT BE. PENDING_BUILD promises "the 3-hourly reconcile re-drives it
#    automatically". services-ci is path-scoped, so a dispatched sha that did not touch this
#    service NEVER gains a pact version and that promise is false. If someone "simplifies"
#    NOT_ASKED away into PENDING_BUILD, this is what goes red.
if [ "$(PACT_VERSION_PRESENT=no EVENT_NAME=workflow_dispatch bash "$CLASSIFY" openbank-demo-service </dev/null | cut -f1)" = "PENDING_BUILD" ]; then
  echo "  FAIL dispatch must not borrow PENDING_BUILD's self-clearing promise"
  fails=$((fails + 1))
else
  echo "  ok   dispatch is not labelled PENDING_BUILD"
fi

# 10. REGRESSION GUARD, the direction that would break the fleet. The push path is where
#     "no version for this commit" really does mean "the build has not finished", and that
#     is most services on most commits. Widening NOT_ASKED to all events relabels every
#     ordinary push block and silences the reconcile story. This is case 1 with the event
#     made explicit.
check "push + no version → still PENDING_BUILD" PENDING_BUILD no "$NO_VERIFIED_PACT" push
check "no EVENT_NAME + no version → still PENDING_BUILD" PENDING_BUILD no "$NO_VERIFIED_PACT"

# 11. NOT_ASKED is narrow. A dispatch is only "never asked" when the version is genuinely
#     missing AND the pacticipant is known; every other probe result keeps its own class, or
#     the label would spread over blocks the gate DID answer.
check "dispatch + version present + unverified → UNVERIFIED" UNVERIFIED yes "$NO_VERIFIED_PACT" workflow_dispatch
check "dispatch + probe inconclusive → UNKNOWN" UNKNOWN unknown "$NO_VERIFIED_PACT" workflow_dispatch
check "dispatch + pacticipant absent → NO_CONTRACTS" NO_CONTRACTS absent "" workflow_dispatch

# 12. Ordering: NOT_ASKED is checked BEFORE the regression rule, unlike every other class.
#     On these inputs can-i-deploy was never invoked, so text on stdin is not a verdict and
#     reporting REGRESSION from it would name a verification failure the gate never observed.
#     This also makes the equivalence in case 13 hold for ANY stdin, not just empty stdin.
check "dispatch + no version + regression-looking stdin → still NOT_ASKED" NOT_ASKED no "$VERIFICATION_FAILED" workflow_dispatch

# 13. THE DRIFT TEST. NOT_ASKED must fire on exactly the inputs where the selector REFUSEs —
#     nothing structural forces that, they are two files. Assert the equivalence over the
#     whole (probe × event) cross-product, so changing either condition alone goes red.
SHA_FIXTURE="0e32873f8c52d37e1b6530e5bd5e94275e5cefae"
for p in yes no absent unknown "equivalent:${SHA_FIXTURE}"; do
  for e in push workflow_dispatch schedule; do
    sel="$(PACT_VERSION_PRESENT="$p" EVENT_NAME="$e" bash "$RESOLVE" openbank-demo-service "$SHA_FIXTURE" | cut -f1)"
    cls="$(PACT_VERSION_PRESENT="$p" EVENT_NAME="$e" bash "$CLASSIFY" openbank-demo-service </dev/null | cut -f1)"
    if [ "$sel" = "REFUSE" ] && [ "$cls" != "NOT_ASKED" ]; then
      echo "  FAIL (${p},${e}): selector REFUSEd but classifier said ${cls}, not NOT_ASKED"
      fails=$((fails + 1))
    elif [ "$sel" != "REFUSE" ] && [ "$cls" = "NOT_ASKED" ]; then
      echo "  FAIL (${p},${e}): classifier said NOT_ASKED but the selector chose '${sel}' — the gate WAS asked"
      fails=$((fails + 1))
    else
      echo "  ok   (${p},${e}) selector/classifier agree"
    fi
  done
done

# 13b. Completed-CI handoff (#19387). The gate hands the selector `workflow_dispatch`, so the
#      classifier is told the real trigger via HANDOFF_EVENT. Same class, but the text must not
#      call a workflow_run refusal "a manual dispatch". Without HANDOFF_EVENT nothing changes.
for p in no absent; do
  line="$(PACT_VERSION_PRESENT="$p" EVENT_NAME=workflow_dispatch HANDOFF_EVENT=workflow_run \
    bash "$CLASSIFY" openbank-demo-service </dev/null)"
  if [ "$(cut -f1 <<< "$line")" = NOT_ASKED ] && ! grep -qi 'manual dispatch' <<< "$line" \
     && grep -q 'follows Services CI' <<< "$line"; then
    echo "  ok   handoff (${p}) → NOT_ASKED without 'manual dispatch'"
  else
    echo "  FAIL handoff (${p}): ${line}"
    fails=$((fails + 1))
  fi
done
for p in yes unknown "equivalent:${SHA_FIXTURE}"; do
  cls="$(PACT_VERSION_PRESENT="$p" EVENT_NAME=workflow_dispatch HANDOFF_EVENT=workflow_run \
    bash "$CLASSIFY" openbank-demo-service </dev/null | cut -f1)"
  plain="$(PACT_VERSION_PRESENT="$p" EVENT_NAME=workflow_dispatch \
    bash "$CLASSIFY" openbank-demo-service </dev/null | cut -f1)"
  if [ "$cls" = "$plain" ] && [ "$cls" != NOT_ASKED ]; then
    echo "  ok   handoff (${p}) keeps class ${cls}"
  else
    echo "  FAIL handoff (${p}): ${cls} vs ${plain}"
    fails=$((fails + 1))
  fi
done
# A real manual dispatch keeps its own wording even if the variable leaks in as something else.
line="$(PACT_VERSION_PRESENT=no EVENT_NAME=workflow_dispatch HANDOFF_EVENT=workflow_dispatch \
  bash "$CLASSIFY" openbank-demo-service </dev/null)"
if grep -q 'manual dispatch' <<< "$line"; then echo "  ok   dispatch keeps 'manual dispatch'"; else echo "  FAIL dispatch wording: ${line}"; fails=$((fails + 1)); fi

# 14-17 (#3223). The counterpart probe decides DURABILITY, and it must beat both classes
#     that carry a self-clearing promise. The measured case is the one that matters: on run
#     31080511057 every blocked service had PACT_VERSION_PRESENT=no, so all six reported
#     PENDING_BUILD and promised a reconcile, while all seven counterpart versions the
#     verdicts named carried zero pacts. Case 14 is that exact input.
check_cp() { # <name> <want> <present> <cp-state> [event]
  local name="$1" want="$2" present="$3" cp="$4" event="${5:-}" got
  got="$(PACT_VERSION_PRESENT="$present" EVENT_NAME="$event" COUNTERPART_STATE="$cp" \
    COUNTERPART_DETAIL="openbank-ledger-service@a5e5d32a" \
    bash "$CLASSIFY" openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f1)"
  if [ "$got" = "$want" ]; then
    echo "  ok   ${name} → ${got}"
  else
    echo "  FAIL ${name}: want ${want}, got ${got}"
    fails=$((fails + 1))
  fi
}
check_cp "contentless counterpart beats PENDING_BUILD" UNVERIFIABLE no contentless
check_cp "contentless counterpart beats UNVERIFIED"    UNVERIFIABLE yes contentless
check_cp "healthy counterparts keep PENDING_BUILD"     PENDING_BUILD no has-pacts
check_cp "healthy counterparts keep UNVERIFIED"        UNVERIFIED yes has-pacts
check_cp "unprobed counterparts keep the class"        PENDING_BUILD no unknown
# A REGRESSION is an observed verification FAILURE and outranks everything: relabelling it
# UNVERIFIABLE would hide a real broken contract behind a bookkeeping explanation.
got_reg="$(PACT_VERSION_PRESENT=yes COUNTERPART_STATE=contentless bash "$CLASSIFY" \
  openbank-demo-service <<< "$VERIFICATION_FAILED" | cut -f1)"
if [ "$got_reg" = "REGRESSION" ]; then
  echo "  ok   regression outranks contentless → REGRESSION"
else
  echo "  FAIL regression outranks contentless: got ${got_reg}"
  fails=$((fails + 1))
fi
# The UNVERIFIABLE message must NAME the versions and must not promise a reconcile.
msg_uv="$(PACT_VERSION_PRESENT=no COUNTERPART_STATE=contentless \
  COUNTERPART_DETAIL="openbank-ledger-service@a5e5d32a" bash "$CLASSIFY" \
  openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f2-)"
case "$msg_uv" in
  *"openbank-ledger-service@a5e5d32a"*) echo "  ok   UNVERIFIABLE names the version" ;;
  *) echo "  FAIL UNVERIFIABLE does not name the version: ${msg_uv}"; fails=$((fails + 1)) ;;
esac
if grep -qE 'clears within one reconcile|re-drives it automatically' <<< "$msg_uv"; then
  echo "  FAIL UNVERIFIABLE repeats a self-clearing promise: ${msg_uv}"
  fails=$((fails + 1))
else
  echo "  ok   UNVERIFIABLE makes no self-clearing promise"
fi
# An unprovable promise must be MARKED unprovable, not silently repeated.
msg_unk="$(PACT_VERSION_PRESENT=no COUNTERPART_STATE=unknown bash "$CLASSIFY" \
  openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f2-)"
case "$msg_unk" in
  *unproven*) echo "  ok   unprobed counterparts qualify the promise" ;;
  *) echo "  FAIL unprobed counterparts do not qualify the promise: ${msg_unk}"; fails=$((fails + 1)) ;;
esac

# ── issue #6568: provider-live is a THIRD counterpart state, not a flavour of contentless ──
# The six services blocked for 40 hours on run 32599859753 all reached UNVERIFIABLE through
# COUNTERPART_STATE=contentless on a counterpart that was demonstrably verifiable. These cases
# pin the new state's class, its precedence, and — the load-bearing part — that its message
# carries a runnable remedy rather than the advice to redeploy a healthy provider.
PL_DETAIL="openbank-product-catalog@af04613a74c7d2cb27baf1b681448ebd3e3c7c33"
check_pl() { # <name> <want> <present> [event]
  local name="$1" want="$2" present="$3" event="${4:-}" got
  got="$(PACT_VERSION_PRESENT="$present" EVENT_NAME="$event" COUNTERPART_STATE=provider-live \
    COUNTERPART_DETAIL="$PL_DETAIL" bash "$CLASSIFY" openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f1)"
  if [ "$got" = "$want" ]; then echo "  ok   ${name} → ${got}"
  else echo "  FAIL ${name}: want ${want}, got ${got}"; fails=$((fails + 1)); fi
}
check_pl "provider-live beats PENDING_BUILD" PROVIDER_UNVERIFIED no
check_pl "provider-live beats UNVERIFIED"    PROVIDER_UNVERIFIED yes
# It must NOT be UNVERIFIABLE — that is the exact mislabel #6568 is about, and the one a
# "simplification" back to a single contentless branch would reintroduce.
got_pl="$(PACT_VERSION_PRESENT=no COUNTERPART_STATE=provider-live COUNTERPART_DETAIL="$PL_DETAIL" \
  bash "$CLASSIFY" openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f1)"
if [ "$got_pl" = "UNVERIFIABLE" ]; then
  echo "  FAIL provider-live must not be labelled UNVERIFIABLE (#6568)"; fails=$((fails + 1))
else
  echo "  ok   provider-live is not UNVERIFIABLE"
fi
# A REGRESSION still outranks it: an observed verification FAILURE is not a missing one.
got_plr="$(PACT_VERSION_PRESENT=yes COUNTERPART_STATE=provider-live COUNTERPART_DETAIL="$PL_DETAIL" \
  bash "$CLASSIFY" openbank-demo-service <<< "$VERIFICATION_FAILED" | cut -f1)"
if [ "$got_plr" = "REGRESSION" ]; then echo "  ok   regression outranks provider-live → REGRESSION"
else echo "  FAIL regression outranks provider-live: got ${got_plr}"; fails=$((fails + 1)); fi
# The message is the whole point: it must name a runnable dispatch at the counterpart's exact
# deployed sha, and must not repeat either self-clearing promise.
msg_pl="$(PACT_VERSION_PRESENT=no COUNTERPART_STATE=provider-live COUNTERPART_DETAIL="$PL_DETAIL" \
  bash "$CLASSIFY" openbank-demo-service <<< "$NO_VERIFIED_PACT" | cut -f2-)"
case "$msg_pl" in
  *"verify-provider.yml -f service=openbank-product-catalog -f provider_version=af04613a74c7d2cb27baf1b681448ebd3e3c7c33 -f consumer=openbank-demo-service "*)
    echo "  ok   PROVIDER_UNVERIFIED names a runnable remedy at the exact sha" ;;
  *) echo "  FAIL PROVIDER_UNVERIFIED remedy is not runnable: ${msg_pl}"; fails=$((fails + 1)) ;;
esac
if grep -qE 'clears within one reconcile|re-drives it automatically' <<< "$msg_pl"; then
  echo "  FAIL PROVIDER_UNVERIFIED repeats a self-clearing promise: ${msg_pl}"; fails=$((fails + 1))
else
  echo "  ok   PROVIDER_UNVERIFIED makes no self-clearing promise"
fi
# ...and it must not repeat UNVERIFIABLE's remedy, which is the wrong action for a healthy
# provider and is what kept #6568 open.
if grep -q 'deployed at a version that actually published pacts' <<< "$msg_pl"; then
  echo "  FAIL PROVIDER_UNVERIFIED repeats UNVERIFIABLE's redeploy advice: ${msg_pl}"; fails=$((fails + 1))
else
  echo "  ok   PROVIDER_UNVERIFIED does not advise redeploying a healthy provider"
fi

# ── a provider that publishes pacts itself, blocked at its RECORDED sandbox version ─────────
# The verdict of runs 52031241341 and 52051160565, service name replaced. Three providers had no
# verification at the version recorded for the sandbox; all three publish pacts of their own, so
# the probe said `has-pacts` and the job promised "one reconcile tick". The reconciler asks only
# about the provider's latest main version, listed nothing as owed, and the block came back.
OWED_ACCOUNT=dcaaec219cd66bda771dd2a143b4933caf9e0a3a
OWED_CONSENT=0a1ba959de30279f202ba607d72825fa9c325a86
OWED_TRANSACTION=1dfb107d85166ed5364cbd6289f01598d71c5430
owed_line() { # <provider> <sha>
  printf '\033[31mThere is no verified pact between version %s of openbank-demo-service and the version of %s currently in sandbox (%s)\033[0m\n' \
    d1fe2830347c6af1e1a8a658e2d1e4de3e73de31 "$1" "$2"
}
OWED_VERDICT="Computer says no

CONSUMER              | C.VERSION  | PROVIDER                      | P.VERSION  | SUCCESS? | RESULT#
----------------------|------------|-------------------------------|------------|----------|--------
openbank-demo-service | d1fe283... | openbank-account-service      | ???        | ???      |        
openbank-demo-service | d1fe283... | openbank-consent-service      | ???        | ???      |        
openbank-demo-service | d1fe283... | openbank-tpp-registry-service | 1dfb107... | true     | 1      
openbank-demo-service | d1fe283... | openbank-transaction-service  | ???        | ???      |        

$(owed_line openbank-account-service "$OWED_ACCOUNT")
$(owed_line openbank-consent-service "$OWED_CONSENT")
$(owed_line openbank-transaction-service "$OWED_TRANSACTION")"
classify_owed() { # <present> <cp-state> <verdict>
  PACT_VERSION_PRESENT="$1" COUNTERPART_STATE="$2" bash "$CLASSIFY" openbank-demo-service <<< "$3"
}
expect_has() { # <name> <line> <text>
  case "$2" in
    *"$3"*) echo "  ok   $1" ;;
    *) echo "  FAIL $1: '$3' not in: $2"; fails=$((fails + 1)) ;;
  esac
}
expect_not() { # <name> <line> <text>
  case "$2" in
    *"$3"*) echo "  FAIL $1: '$3' in: $2"; fails=$((fails + 1)) ;;
    *) echo "  ok   $1" ;;
  esac
}
for present in yes "equivalent:${SHA_FIXTURE}"; do
  for state in has-pacts unknown none; do
    line="$(classify_owed "$present" "$state" "$OWED_VERDICT")"
    expect_has "recorded provider versions (${present%%:*},${state}) → PROVIDER_UNVERIFIED" "$line" "PROVIDER_UNVERIFIED	"
    expect_not "recorded provider versions (${present%%:*},${state}) promise no tick" "$line" "normally clears"
  done
done
line="$(classify_owed yes has-pacts "$OWED_VERDICT")"
# Every provider is named with its full recorded sha and its own command, not only the first.
for pair in "openbank-account-service $OWED_ACCOUNT" "openbank-consent-service $OWED_CONSENT"; do
  cp="${pair% *}"; sha="${pair#* }"
  expect_has "names ${cp} at its recorded sha" "$line" "${cp}@${sha}"
  expect_has "gives the call for ${cp}" "$line" \
    "gh workflow run verify-provider.yml -f service=${cp} -f provider_version=${sha} -f consumer=openbank-demo-service"
done
# verify-provider.sh refuses a consumer filter for transaction-service, so the call has none.
expect_has "gives the call for transaction-service" "$line" \
  "gh workflow run verify-provider.yml -f service=openbank-transaction-service -f provider_version=${OWED_TRANSACTION}"
expect_not "no consumer filter for transaction-service" "$line" \
  "provider_version=${OWED_TRANSACTION} -f consumer="
# A provider that IS verified at its recorded version is not listed as owed.
expect_not "a verified provider is not named" "$line" "openbank-tpp-registry-service"
# One line, two fields: the caller cuts the class and the reason at the TAB.
if [ "$(wc -l <<< "$line" | tr -d ' ')" = 1 ] && [ "$(tr -cd '\t' <<< "$line" | wc -c | tr -d ' ')" = 1 ]; then
  echo "  ok   one line with one TAB"
else
  echo "  FAIL one line with one TAB: ${line}"; fails=$((fails + 1))
fi

# NEGATIVE: this service is the PROVIDER and the sandbox version is a consumer's. Verifying the
# counterpart would replay the wrong side, so the call must not be offered.
AS_PROVIDER="CONSUMER                 | C.VERSION  | PROVIDER              | P.VERSION | SUCCESS? | RESULT#
-------------------------|------------|-----------------------|-----------|----------|--------
openbank-account-service | dcaaec2... | openbank-demo-service | ???       | ???      |        

$(owed_line openbank-account-service "$OWED_ACCOUNT")"
line="$(classify_owed yes has-pacts "$AS_PROVIDER")"
expect_has "blocked as provider keeps UNVERIFIED" "$line" "UNVERIFIED	a version exists"
expect_not "blocked as provider offers no call for the consumer" "$line" "service=openbank-account-service"
# NEGATIVE: both directions exist and only the other one is unverified. This service's own pact is
# verified there, and another consumer's missing verification is not this service's.
BOTH_WAYS="CONSUMER                 | C.VERSION  | PROVIDER                 | P.VERSION  | SUCCESS? | RESULT#
-------------------------|------------|--------------------------|------------|----------|--------
openbank-demo-service    | d1fe283... | openbank-account-service | dcaaec2... | true     | 1      
openbank-account-service | dcaaec2... | openbank-demo-service    | ???        | ???      |        
openbank-other-service   | d1fe283... | openbank-account-service | ???        | ???      |        

$(owed_line openbank-account-service "$OWED_ACCOUNT")"
expect_has "a verified own pact is not owed" "$(classify_owed yes has-pacts "$BOTH_WAYS")" "UNVERIFIED	a version exists"
# NEGATIVE: this commit's own build has published nothing yet. Its verdict is about another
# version of this service, so the class stays PENDING_BUILD.
expect_has "unpublished commit keeps PENDING_BUILD" "$(classify_owed no has-pacts "$OWED_VERDICT")" "PENDING_BUILD	"
# NEGATIVE: an observed failure and a version nothing can verify both outrank a missing one.
expect_has "a failed verification still wins" \
  "$(classify_owed yes has-pacts "$OWED_VERDICT
The verification for the pact between openbank-demo-service and openbank-ledger-service failed")" "REGRESSION	"
expect_has "contentless still wins" "$(classify_owed yes contentless "$OWED_VERDICT")" "UNVERIFIABLE	"
# provider-live names one provider in its detail; the verdict may name more.
line="$(PACT_VERSION_PRESENT=yes COUNTERPART_STATE=provider-live \
  COUNTERPART_DETAIL="openbank-consent-service@${OWED_CONSENT}" bash "$CLASSIFY" openbank-demo-service <<< "$OWED_VERDICT")"
expect_has "provider-live also names the other owed providers" "$line" "service=openbank-account-service"

# 7. Missing argument is a usage error, not a silent classification.
if PACT_VERSION_PRESENT=no bash "$CLASSIFY" </dev/null >/dev/null 2>&1; then
  echo "  FAIL missing-service-arg: expected non-zero exit"
  fails=$((fails + 1))
else
  echo "  ok   missing-service-arg → non-zero exit"
fi

if [ "$fails" -ne 0 ]; then
  echo "FAILED: ${fails} case(s)"
  exit 1
fi
echo "PASS"
