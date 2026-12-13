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
# WHAT IS AND IS NOT A FINDING
#   flagged   `Unconfined` (Dispatchers.Unconfined or an imported bare Unconfined) anywhere inside
#             the braces of a `subscribeAndAwait { ... }` call, in */src/main/kotlin
#   allowed   Unconfined outside any subscribeAndAwait block; subscribeAndAwait without Unconfined
#   Comments and string literals are blanked before scanning, so prose naming the shape is inert.
#
# RATCHET
#   BASELINE holds "<path>|<enclosing fun>" keys. A NEW occurrence fails; a baseline entry that no
#   longer occurs fails too ("stale -- remove it"), so the list only shrinks. Migration tracked in
#   the follow-up issue named in the gate entry.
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

BASELINE: set[str] = {
    # BASELINE-START (generated 2026-12-13; shrink-only; migration tracked in #18759)
    "openbank-authz-policy-auditor/src/main/kotlin/com/openbank/authzaudit/application/workflow/CollectPolicyScanActivityImpl.kt|runOnVertxContext",
    "openbank-authz-policy-auditor/src/main/kotlin/com/openbank/authzaudit/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-campaign-service/src/main/kotlin/com/openbank/campaign/application/workflow/CampaignEnrolmentSweepActivitiesImpl.kt|runBlockingOnWorker",
    "openbank-campaign-service/src/main/kotlin/com/openbank/campaign/application/workflow/CampaignJourneyActivitiesImpl.kt|runBlockingOnWorker",
    "openbank-copilot-service/src/main/kotlin/com/openbank/copilot/infrastructure/persistence/PostgresConversationStore.kt|vtx",
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CiGateProfileActivity.kt|collectGateProfile",
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CollectSignalsActivityImpl.kt|runOnVertxContext",
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/CpuOptimizationAdvisoryActivity.kt|runOnVertxContext",
    "openbank-devops-agent/src/main/kotlin/com/openbank/devops/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-docs-truth-agent/src/main/kotlin/com/openbank/docstruth/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/usecase/PaymentHoldResolutionService.kt|record",
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/workflow/DomesticPaymentActivitiesImpl.kt|vtx",
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/application/workflow/PaymentAdmissionActivitiesImpl.kt|vtx",
    "openbank-finops-agent/src/main/kotlin/com/openbank/finops/application/workflow/CollectMetricsActivityImpl.kt|runOnVertxContext",
    "openbank-finops-agent/src/main/kotlin/com/openbank/finops/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-flaky-test-hunter/src/main/kotlin/com/openbank/flakytest/application/workflow/CollectTestScanActivityImpl.kt|runOnVertxContext",
    "openbank-fx-service/src/main/kotlin/com/openbank/fx/application/workflow/FxActivitiesImpl.kt|vtx",
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/CollectMergedPrsActivityImpl.kt|runOnVertxContext",
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/DetectViolationsActivityImpl.kt|runOnVertxContext",
    "openbank-governance-auditor/src/main/kotlin/com/openbank/govaudit/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-libs-testing/src/main/kotlin/com/openbank/libs/testing/outbox/OutboxDispatchConformanceIT.kt|onEventLoop",
    "openbank-libs-testing/src/main/kotlin/com/openbank/libs/testing/outbox/OutboxRepositoryV2ConformanceIT.kt|onEventLoop",
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/exit/temporal/ExitTemporal.kt|vtx",
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/onboarding/temporal/PensionTemporal.kt|onWorker",
    "openbank-release-steward/src/main/kotlin/com/openbank/releasesteward/application/workflow/CollectRepoStateActivityImpl.kt|runOnVertxContext",
    "openbank-release-steward/src/main/kotlin/com/openbank/releasesteward/application/workflow/DiagnoseAndProposeActivityImpl.kt|runOnVertxContext",
    "openbank-sepa-payment/src/main/kotlin/com/openbank/sepa/application/workflow/SepaPaymentActivitiesImpl.kt|runOnVertxContext",
    "openbank-settlement-service/src/main/kotlin/com/openbank/settlement/application/workflow/LedgerSettlementActivitiesImpl.kt|runOnVertxContext",
    "openbank-settlement-service/src/main/kotlin/com/openbank/settlement/application/workflow/SettlementActivitiesImpl.kt|runOnVertxContext",
    "openbank-transaction-service/src/main/kotlin/com/openbank/transaction/application/workflow/PaymentActivitiesImpl.kt|runOnVertxContext",
    # BASELINE-END
}

CALL_RE = re.compile(r"\bsubscribeAndAwait\s*(?:<[^>{}]*>\s*)?(\(\s*\)\s*)?\{")
UNCONFINED_RE = re.compile(r"\bUnconfined\b")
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
    for m in CALL_RE.finditer(s):
        brace = m.end() - 1
        end = match_close(s, brace)
        if not UNCONFINED_RE.search(s, brace, end):
            continue
        funs = list(FUN_RE.finditer(s, 0, m.start()))
        symbol = funs[-1].group(1) if funs else "<top-level>"
        yield {
            "key": f"{path}|{symbol}",
            "file": path,
            "line": s.count("\n", 0, m.start()) + 1,
            "symbol": symbol,
        }


def scan(root: str):
    base = pathlib.Path(root)
    findings, walked = [], 0
    for p in sorted(base.glob("*/src/main/kotlin/**/*.kt")):
        if "/build/" in str(p):
            continue
        walked += 1
        raw = p.read_text(encoding="utf-8", errors="replace")
        if "subscribeAndAwait" not in raw:
            continue
        findings.extend(scan_source(raw, str(p.relative_to(base))))
    return findings, walked


SELF_TEST_SOURCE = '''
package com.openbank.demo

import kotlinx.coroutines.Dispatchers.Unconfined

/** Prose: fun prose() = subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined) } stays inert. */
class Demo {
    protected open fun <T> flagDispatchers(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    private fun <T> flagBareImport(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { CoroutineScope(Unconfined).async { block() }.asUni() }

    fun flagNested() {
        VertxContextSupport.subscribeAndAwait {
            val x = listOf(1).map { it + 1 }
            CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).async { x }.asUni()
        }
    }

    fun okHelper() = runOnSafeVertxContext { 1 }

    fun okOtherDispatcher() = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Default).async { 1 }.asUni()
    }

    fun okOutside() {
        CoroutineScope(Dispatchers.Unconfined).launch { }
        VertxContextSupport.subscribeAndAwait { Uni.createFrom().item(1) }
    }

    // fun commentedOut() = subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined) }
    fun okLiteral() = "subscribeAndAwait { Dispatchers.Unconfined }"
}
'''

SELF_TEST_FLAG = {"flagDispatchers", "flagBareImport", "flagNested"}
SELF_TEST_ALLOW = {"okHelper", "okOtherDispatcher", "okOutside", "commentedOut", "okLiteral", "prose"}


def self_test() -> int:
    found = {f["symbol"] for f in scan_source(SELF_TEST_SOURCE, "Demo.kt")}
    failures = 0
    for w in sorted(SELF_TEST_FLAG):
        ok = w in found
        print(f"{'pass' if ok else 'FAIL'}  must flag   {w}")
        failures += 0 if ok else 1
    for w in sorted(SELF_TEST_ALLOW):
        ok = w not in found
        print(f"{'pass' if ok else 'FAIL'}  must allow  {w}")
        failures += 0 if ok else 1
    extra = found - SELF_TEST_FLAG
    if extra:
        print(f"FAIL  unexpected findings {sorted(extra)}")
        failures += 1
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
        for k in sorted({f["key"] for f in findings}):
            print(k)
        return 0
    gatelib.subjects(walked, "non-test .kt files walked")
    rc = 0
    keys = {f["key"] for f in findings}
    for f in sorted(findings, key=lambda x: (x["file"], x["line"])):
        if f["key"] in BASELINE:
            print(f"baselined {f['file']}:{f['line']} {f['symbol']}")
            continue
        rc = 1
        print(f"::error file={f['file']},line={f['line']}::{f['symbol']} runs a coroutine on "
              f"Dispatchers.Unconfined inside subscribeAndAwait — after its first await it leaves the safe "
              f"Vert.x context and Hibernate Reactive refuses. Use "
              f"com.openbank.libs.vertx.runOnSafeVertxContext(block) instead.")
    for stale in sorted(BASELINE - keys):
        rc = 1
        print(f"::error::baseline entry '{stale}' no longer occurs — it was fixed; remove it from BASELINE.")
    print(f"{len(findings)} finding(s), {len(BASELINE)} baseline key(s)")
    return rc


if __name__ == "__main__":
    sys.exit(main())
