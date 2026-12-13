#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# `Dispatchers.Unconfined` inside a `VertxContextSupport.subscribeAndAwait { ... }` block loses the
# safe Vert.x context after the first suspension, and the next Hibernate Reactive call fails with
# "The current operation requires a safe (isolated) Vert.x sub-context" (control-liveness-sentinel
# activity `Diagnose`, sandbox 2026-12-13; follow-up of #18155).
#
# THE MECHANISM
#   subscribeAndAwait runs its lambda on a safe duplicated context. `Unconfined` only STARTS the
#   coroutine there: every continuation resumes on whatever thread completed the awaited future --
#   an async REST client's own Vert.x context, or a JDK HttpClient executor thread. Anything
#   reactive-persistence after that await then runs on an unflagged context, or none. It is latent
#   until an async await precedes a `withTransaction`, which is why it hid for months.
#   The fix is `com.openbank.libs.vertx.runOnSafeVertxContext(block)` (openbank-libs-runtime), which
#   dispatches every continuation back onto the captured context.
#
# WHAT IS AND IS NOT A FINDING (structural, file-scoped -- not block-scoped)
#   flagged   every use of an `Unconfined` token -- `Dispatchers.Unconfined`, a bare imported
#             `Unconfined`, or an import alias (`import kotlinx.coroutines.Dispatchers.Unconfined as U`
#             makes every `U` a use) -- in a */src/main/kotlin file whose CODE also calls any
#             `VertxContextSupport` entry point (`subscribeAndAwait`, `subscribe`, ...), which covers
#             the `subscribe({ uni(CoroutineScope(Dispatchers.Unconfined)) { ... }.toMulti() }, ...)`
#             startup form too. File scope on purpose: a dispatcher built in a helper or a field
#             and passed into the block is the same defect and a brace-matcher cannot see it.
#   allowed   files that do not call subscribeAndAwait; import lines themselves (only uses count)
#   Comments, string and char literals are blanked before scanning, so prose naming the shape is
#   inert and a '{' char literal cannot unbalance anything.
#
# RATCHET
#   BASELINE maps "<path>|<enclosing fun>" to the number of uses under that key. A NEW key fails, a
#   key whose count GROWS fails (a second use added under a baselined function is not grandfathered),
#   and a key that no longer occurs or whose count shrank fails as stale.
#   Contract: the baseline is SHRINK-ONLY for existing keys. It may GROW only when detection scope
#   widens (a new entry point or form is recognised), and every key added that way must carry an
#   inline comment naming its issue (`# #NNNN — ...`). EVERY key line carries its own issue
#   reference (no header exemption); a key without one fails the plain run and the self-test.
#
# EXIT CODES
#   0  no new occurrences, no stale baseline entries
#   1  a new occurrence, or a stale baseline entry
#   2  the check could not run, or the self-test failed. Never conflated with 0.
#
# Run:  python3 .github/scripts/check-unconfined-in-subscribe-and-await.py [--root .] [--self-test]

import argparse
import pathlib
import re
import sys

import gatelib

BASELINE: dict[str, int] = {
    # BASELINE-START (generated 2026-12-13; shrink-only; migration tracked in #18759)
    "openbank-authz-policy-auditor/src/main/kotlin/com/openbank/authzaudit/application/workflow/CollectPolicyScanActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-authz-policy-auditor/src/main/kotlin/com/openbank/authzaudit/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-campaign-service/src/main/kotlin/com/openbank/campaign/application/workflow/CampaignEnrolmentSweepActivitiesImpl.kt|runBlockingOnWorker": 1,  # #18759 — migration tracked
    "openbank-campaign-service/src/main/kotlin/com/openbank/campaign/application/workflow/CampaignJourneyActivitiesImpl.kt|runBlockingOnWorker": 1,  # #18759 — migration tracked
    "openbank-card-issuance-service/src/main/kotlin/com/openbank/cardissuance/infrastructure/startup/CardPanKeyReencryptStarter.kt|onStartup": 1,  # #18759 — found by scope widening to VertxContextSupport.subscribe
    "openbank-card-issuance-service/src/main/kotlin/com/openbank/cardissuance/infrastructure/startup/CardPanVaultBackfillStarter.kt|onStartup": 1,  # #18759 — found by scope widening to VertxContextSupport.subscribe
    "openbank-copilot-service/src/main/kotlin/com/openbank/copilot/infrastructure/persistence/PostgresConversationStore.kt|vtx": 1,  # #18759 — migration tracked
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CiGateProfileActivity.kt|collectGateProfile": 1,  # #18759 — migration tracked
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CollectSignalsActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CpuOptimizationAdvisoryActivity.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-docs-truth-agent/src/main/kotlin/com/openbank/docstruth/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/usecase/PaymentHoldResolutionService.kt|record": 1,  # #18759 — migration tracked
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/workflow/DomesticPaymentActivitiesImpl.kt|vtx": 1,  # #18759 — migration tracked
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/workflow/PaymentAdmissionActivitiesImpl.kt|vtx": 1,  # #18759 — migration tracked
    "openbank-finops-agent/src/main/kotlin/com/openbank/finops/application/workflow/CollectMetricsActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-finops-agent/src/main/kotlin/com/openbank/finops/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-flaky-test-hunter/src/main/kotlin/com/openbank/flakytest/application/workflow/CollectTestScanActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-fx-service/src/main/kotlin/com/openbank/fx/application/workflow/FxActivitiesImpl.kt|vtx": 1,  # #18759 — migration tracked
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/CollectMergedPrsActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/DetectViolationsActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-libs-testing/src/main/kotlin/com/openbank/libs/testing/outbox/OutboxDispatchConformanceIT.kt|onEventLoop": 1,  # #18759 — migration tracked
    "openbank-libs-testing/src/main/kotlin/com/openbank/libs/testing/outbox/OutboxRepositoryV2ConformanceIT.kt|onEventLoop": 1,  # #18759 — migration tracked
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/exit/temporal/ExitTemporal.kt|vtx": 1,  # #18759 — migration tracked
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/onboarding/temporal/PensionTemporal.kt|onWorker": 1,  # #18759 — migration tracked
    "openbank-release-steward/src/main/kotlin/com/openbank/releasesteward/application/workflow/CollectRepoStateActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-release-steward/src/main/kotlin/com/openbank/releasesteward/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-sepa-payment/src/main/kotlin/com/openbank/sepa/application/workflow/SepaPaymentActivitiesImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-settlement-service/src/main/kotlin/com/openbank/settlement/application/workflow/LedgerSettlementActivitiesImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-settlement-service/src/main/kotlin/com/openbank/settlement/application/workflow/SettlementActivitiesImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    "openbank-transaction-service/src/main/kotlin/com/openbank/transaction/application/workflow/PaymentActivitiesImpl.kt|runOnVertxContext": 1,  # #18759 — migration tracked
    # BASELINE-END
}

# Any VertxContextSupport entry point (subscribeAndAwait, subscribe, executeBlocking, ...) or a
# statically imported subscribeAndAwait/subscribe.
CALL_RE = re.compile(r"\bVertxContextSupport\s*\.\s*\w+|\bsubscribeAndAwait\b|(?<![.\w])subscribe\s*\(\s*\{")
ALIAS_RE = re.compile(r"^\s*import\s+kotlinx\.coroutines\.Dispatchers\.Unconfined\s+as\s+([A-Za-z_]\w*)", re.M)
IMPORT_LINE_RE = re.compile(r"^\s*import\s.*$", re.M)
FUN_RE = re.compile(r"\bfun\s+(?:<[^>]*>\s*)?(?:[A-Za-z_][\w.]*\.)?([A-Za-z_]\w*)\s*\(")


def blank(src: str) -> str:
    """Blank comments (nesting block comments) and string literals, preserving offsets/newlines."""
    out = list(src)
    i, n = 0, len(src)

    def wipe(a, b):
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "

    while i < n:
        if src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            wipe(i, j)
            i = j
        elif src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth, j = depth + 1, j + 2
                elif src.startswith("*/", j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
            wipe(i, j)
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            wipe(i + 3, max(i + 3, j - 3))
            i = j
        elif src[i] == "'":
            j = i + 1
            while j < n and src[j] != "'" and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            wipe(i + 1, min(j, n))
            i = j + 1
        elif src[i] == '"':
            j = i + 1
            while j < n and src[j] != '"' and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            wipe(i + 1, min(j, n))
            i = j + 1
        else:
            i += 1
    return "".join(out)


def match_close(s: str, open_idx: int) -> int:
    depth = 0
    for k in range(open_idx, len(s)):
        if s[k] == "{":
            depth += 1
        elif s[k] == "}":
            depth -= 1
            if depth == 0:
                return k
    return len(s) - 1


def scan_source(src: str, path: str):
    s = blank(src)
    if not CALL_RE.search(s):
        return
    names = {"Unconfined"} | set(ALIAS_RE.findall(s))
    token_re = re.compile(r"\b(?:" + "|".join(sorted(map(re.escape, names))) + r")\b")
    code = IMPORT_LINE_RE.sub(lambda mm: " " * len(mm.group(0)), s)
    for t in token_re.finditer(code):
        funs = list(FUN_RE.finditer(code, 0, t.start()))
        symbol = funs[-1].group(1) if funs else "<top-level>"
        yield {
            "key": f"{path}|{symbol}",
            "file": path,
            "line": code.count("\n", 0, t.start()) + 1,
            "symbol": symbol,
        }


def count_keys(findings) -> dict[str, int]:
    counts: dict[str, int] = {}
    for f in findings:
        counts[f["key"]] = counts.get(f["key"], 0) + 1
    return counts


def evaluate(findings, baseline: dict[str, int]):
    """Return (errors, baselined) for findings against a key -> count baseline."""
    counts = count_keys(findings)
    errors, ok = [], []
    for key, n in sorted(counts.items()):
        allowed = baseline.get(key, 0)
        if n > allowed:
            errors.append(f"{key}: {n} use(s), baseline allows {allowed}")
        else:
            ok.append(key)
    for key, allowed in sorted(baseline.items()):
        if counts.get(key, 0) < allowed:
            errors.append(f"baseline entry '{key}' allows {allowed} but {counts.get(key, 0)} remain — "
                          f"it shrank; lower or remove it.")
    return errors, ok


def scan(root: str):
    base = pathlib.Path(root)
    findings, walked = [], 0
    for p in sorted(base.glob("*/src/main/kotlin/**/*.kt")):
        if "/build/" in str(p):
            continue
        walked += 1
        raw = p.read_text(encoding="utf-8", errors="replace")
        if "Unconfined" not in raw:  # cheap prefilter; scan_source decides structurally
            continue
        findings.extend(scan_source(raw, str(p.relative_to(base))))
    return findings, walked


SELF_TEST_SOURCE = '''
package com.openbank.demo

import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.Dispatchers.Unconfined as U

/** Prose: fun prose() = subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined) } stays inert. */
class Demo {
    protected open fun <T> flagDispatchers(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    private fun <T> flagBareImport(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { CoroutineScope(Unconfined).async { block() }.asUni() }

    private fun <T> flagAlias(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { CoroutineScope(U).async { block() }.asUni() }

    // char literals must not unbalance anything: '{' '}' '\\''
    fun flagAfterCharLiteral() {
        val open = '{'
        val close = '}'
        VertxContextSupport.subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { open }.asUni() }
    }

    // the dispatcher is built OUTSIDE the block and passed in: same defect, same finding
    fun flagHoisted() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        VertxContextSupport.subscribeAndAwait { scope.async { 1 }.asUni() }
    }

    fun okHelper() = runOnSafeVertxContext { 1 }

    fun okOtherDispatcher() = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Default).async { 1 }.asUni()
    }

    // fun commentedOut() = subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined) }
    fun okLiteral() = "subscribeAndAwait { Dispatchers.Unconfined }"
}
'''

SUBSCRIBE_SOURCE = '''
package com.openbank.demo
class Starter {
    fun flagSubscribeForm() {
        VertxContextSupport.subscribe(
            { uni(CoroutineScope(Dispatchers.Unconfined)) { run() }.toMulti() },
            { subscription -> subscription.with({ }, { }) },
        )
    }
}
'''

NO_CALL_SOURCE = '''
package com.openbank.demo
// mentions subscribeAndAwait only in prose
class Other {
    fun okNoSubscribeAndAwait() = CoroutineScope(Dispatchers.Unconfined).launch { }
}
'''

SELF_TEST_FLAG = {"flagSubscribeForm", "flagDispatchers", "flagBareImport", "flagAlias", "flagAfterCharLiteral", "flagHoisted"}
SELF_TEST_ALLOW = {"okHelper", "okOtherDispatcher", "commentedOut", "okLiteral", "prose",
                   "okNoSubscribeAndAwait"}


ISSUE_REF_RE = re.compile(r"#\s*#\d{3,}")


def baseline_block() -> str:
    """The text between BASELINE-START and BASELINE-END in this file (key lines only)."""
    src = pathlib.Path(__file__).read_text(encoding="utf-8")
    block = src[src.index("# BASELINE-START"):src.index("# BASELINE-END")]
    return "\n".join(block.splitlines()[1:]) + "\n"


KEY_LINE_RE = re.compile(r"""^\s*(["'])(?P<key>.+?)\1\s*:\s*\d+\s*,?(?P<tail>.*)$""")


def unattributed_keys(block: str) -> list[str]:
    """Baseline key lines (either quote style) that do not carry their OWN `# #<issue>` comment."""
    bad = []
    for ln in block.splitlines():
        m = KEY_LINE_RE.match(ln)
        if ln.strip()[:1] in ("'", '"') and not (m and ISSUE_REF_RE.search(m.group("tail"))):
            bad.append(ln.strip())
    return bad


def baseline_contract_errors(block: str, baseline: dict) -> list[str]:
    """Every key needs its own issue ref, and the dict must hold exactly the annotated lines --
    so a key added outside the marked block (or in a form the line scan cannot read) fails."""
    errors = [f"baseline key without its own issue reference: {k}" for k in unattributed_keys(block)]
    annotated = [m.group("key") for ln in block.splitlines()
                 if (m := KEY_LINE_RE.match(ln)) and ISSUE_REF_RE.search(m.group("tail"))]
    dupes = sorted({k for k in annotated if annotated.count(k) > 1})
    if dupes:
        errors.append(f"baseline key line(s) appear more than once in the marked block: {dupes}")
    extra = sorted(set(baseline) - set(annotated))
    missing = sorted(set(annotated) - set(baseline))
    if extra or missing:
        errors.append(f"BASELINE keys do not equal the annotated key lines in BASELINE-START/END: "
                      f"not in the block {extra}, not in the dict {missing} — every key must be exactly "
                      f"one line inside the block with its own issue.")
    return errors


def self_test() -> int:
    findings = (list(scan_source(SELF_TEST_SOURCE, "Demo.kt")) + list(scan_source(SUBSCRIBE_SOURCE, "Starter.kt"))
                + list(scan_source(NO_CALL_SOURCE, "Other.kt")))
    found = {f["symbol"] for f in findings}
    failures = 0

    def check(ok, what):
        nonlocal failures
        print(f"{'pass' if ok else 'FAIL'}  {what}")
        failures += 0 if ok else 1

    for w in sorted(SELF_TEST_FLAG):
        check(w in found, f"must flag   {w}")
    for w in sorted(SELF_TEST_ALLOW):
        check(w not in found, f"must allow  {w}")
    extra = found - SELF_TEST_FLAG
    check(not extra, f"no unexpected findings {sorted(extra)}")

    # ratchet: counts, not key membership
    one = [{"key": "A.kt|f"}]
    two = [{"key": "A.kt|f"}, {"key": "A.kt|f"}]
    check(not evaluate(one, {"A.kt|f": 1})[0], "ratchet: baselined key at its count passes")
    check(bool(evaluate(two, {"A.kt|f": 1})[0]), "ratchet: second use under a baselined key FAILS")
    check(bool(evaluate(one, {"A.kt|f": 2})[0]), "ratchet: shrunk count fails as stale")
    check(bool(evaluate([], {"A.kt|f": 1})[0]), "ratchet: vanished key fails as stale")
    check(bool(evaluate(one, {})[0]), "ratchet: new key fails")
    # contract: every baseline key line names its own issue, and the dict matches the lines
    good = '    "a.kt|f": 1,  # #18759 — migration tracked\n'
    check(not baseline_contract_errors(good, {"a.kt|f": 1}), "contract: an annotated key passes")
    check(bool(baseline_contract_errors('    "a.kt|f": 1,\n', {"a.kt|f": 1})), "contract: a bare key FAILS")
    check(bool(baseline_contract_errors('    "a.kt|f": 1,  # no issue here\n', {"a.kt|f": 1})),
          "contract: a comment without an issue FAILS")
    check(bool(baseline_contract_errors(good + "    'b.kt|g': 1,\n", {"a.kt|f": 1, "b.kt|g": 1})),
          "contract: a single-quoted bare key plus its dict entry FAILS")
    check(bool(baseline_contract_errors(good, {"a.kt|f": 1, "x.kt|f": 1})),
          "contract: a dict entry with no line in the block FAILS")
    # count-equal but set-unequal: one key outside the block, one line duplicated inside it
    check(bool(baseline_contract_errors(good + good, {"a.kt|f": 1, "x.kt|f": 1})),
          "contract: a key outside the block plus a duplicated line inside it FAILS")
    check(bool(baseline_contract_errors(good + good, {"a.kt|f": 1})),
          "contract: a duplicated annotated line alone FAILS")
    check(not baseline_contract_errors(baseline_block(), BASELINE), "contract: the real baseline satisfies it")
    print(f"\nself-test: {failures} failure(s)")
    return 0 if failures == 0 else 2


def main() -> int:
    ap = argparse.ArgumentParser(description="No Dispatchers.Unconfined inside subscribeAndAwait (#18155 follow-up)")
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--print-keys", action="store_true", help="print every current key (baseline maintenance)")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    if not pathlib.Path(args.root).is_dir():
        print(f"::error::--root {args.root} is not a directory — the check could not run. NOT a pass.")
        return 2

    findings, walked = scan(args.root)
    if args.print_keys:
        for k, n in sorted(count_keys(findings).items()):
            print(f"{k}\t{n}")
        return 0
    gatelib.subjects(walked, "non-test .kt files walked")
    errors, ok = evaluate(findings, BASELINE)
    errors += baseline_contract_errors(baseline_block(), BASELINE)
    for key in ok:
        print(f"baselined {key}")
    for e in errors:
        print(f"::error::{e} — Dispatchers.Unconfined in a file that bridges with subscribeAndAwait leaves "
              f"the safe Vert.x context after the first await and Hibernate Reactive refuses. Use "
              f"com.openbank.libs.vertx.runOnSafeVertxContext(block) instead (#18759).")
    print(f"{len(findings)} use(s) under {len(count_keys(findings))} key(s); "
          f"baseline {len(BASELINE)} key(s) / {sum(BASELINE.values())} use(s)")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
