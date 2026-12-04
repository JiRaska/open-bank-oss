#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Every INBOUND read of the `X-Customer-Party-Id` header goes through libs-runtime's CustomerContext
# (issue #17843).
#
# THE DEFECT CLASS
#   A resource that writes `if (customerPartyId != null) checkOwnership()` decides "is this call made
#   for a customer?" from the header's PRESENCE. Absence then means "skip the check" — for every
#   caller, including the customer-acting edge that forgot (or was made to drop) the header. The
#   question belongs to the verified token, which CustomerContext answers from `azp`, failing closed
#   (CustomerScope.MissingCustomer) for a customer-acting caller with no header.
#
# WHY THIS SHAPE IS DECIDABLE AND A SEMANTIC CHECK IS NOT
#   "header nullable + conditional ownership" also matches endpoints that correctly serve staff and
#   edge alike, so a gate on the conditional would flag correct code (the reason #17843 declined
#   one). Whether a file reads the header OUTSIDE the primitive is mechanical:
#     finding  the literal "X-Customer-Party-Id" in a src/main .kt file, or a @HeaderParam /
#              getHeaderString on a local constant whose value is that literal
#     finding  @HeaderParam(CustomerContext.HEADER) bound to a variable that never reaches a
#              `scope(` / `resolve(` call in the same file (declared via the primitive, then
#              branched on by hand anyway)
#     exempt   openbank-libs-runtime/.../authz/CustomerContext.kt (the primitive itself)
#     exempt   openbank-customer-edge (the SENDER: it stamps the header, it never trusts it)
#     exempt   an outbound REST client (`interface` + @RegisterRestClient): it SENDS the header
#
# RATCHET
#   Today's sites are baselined per file with their occurrence count. A new file or a higher count
#   fails; a lower count (or a file that is now clean) fails too, as STALE, so the baseline shrinks
#   with each migration and cannot rot.
#
# WHAT IT CANNOT CATCH
#   A variable passed to scope( only inside a helper the route calls (the route itself must call
#   scope( for this check to see it), and a header read through a framework other than JAX-RS annotations/getHeaderString (e.g. a raw Vert.x
#   RoutingContext lookup with a computed name), and a constant defined in one file but used in
#   another under a name that does not resolve here. Neither shape exists on main today.
#
# EXIT CODES  0 clean · 1 new/stale finding · 2 could not run or self-test failed
# Run:  python3 .github/scripts/check-customer-party-header-reads.py [--root .] [--self-test] [--list]

import argparse
import itertools
import pathlib
import re
import sys
import tempfile

import gatelib

HEADER = "X-Customer-Party-Id"
PRIMITIVE = "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/authz/CustomerContext.kt"
EXEMPT_PREFIXES = ("openbank-customer-edge/",)

# Baselined today (2026-12-01, #17843). Lower a count / drop a line as each file migrates.
BASELINE: dict[str, int] = {
    "openbank-account-service/src/main/kotlin/com/openbank/account/infrastructure/rest/AccountResource.kt": 12,
    "openbank-account-service/src/main/kotlin/com/openbank/account/infrastructure/rest/AuthorizationResource.kt": 1,
    "openbank-account-service/src/main/kotlin/com/openbank/account/infrastructure/rest/SavingsProposalResource.kt": 4,
    "openbank-balance-service/src/main/kotlin/com/openbank/balance/infrastructure/rest/BalanceMovementsResource.kt": 2,
    "openbank-balance-service/src/main/kotlin/com/openbank/balance/infrastructure/rest/BalanceResource.kt": 4,
    "openbank-balance-service/src/main/kotlin/com/openbank/balance/infrastructure/rest/LowBalanceAlertResource.kt": 2,
    "openbank-campaign-service/src/main/kotlin/com/openbank/campaign/infrastructure/rest/CampaignInteractionResource.kt": 2,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/ApprovalGroupResource.kt": 6,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/DelegationPortfolioResource.kt": 3,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/DelegationResource.kt": 14,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpClientGrantResource.kt": 3,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpConnectCustomerConnectionResource.kt": 3,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpConnectionActivityIngestResource.kt": 1,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpConnectCustomerResource.kt": 6,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpConnectIssuerResource.kt": 15,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpNativeHandoffCustomerResource.kt": 3,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/McpNativeHandoffIssuerResource.kt": 4,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/PaymentProposalResource.kt": 11,
    "openbank-delegation-service/src/main/kotlin/com/openbank/delegation/infrastructure/rest/SpendReservationResource.kt": 3,
    "openbank-domestic-payment/src/main/kotlin/com/openbank/domestic/infrastructure/rest/BusinessPaymentBatchDraftResource.kt": 4,
    "openbank-incentive-service/src/main/kotlin/com/openbank/incentive/infrastructure/rest/CustomerIncentiveResource.kt": 3,
    "openbank-kyb-service/src/main/kotlin/com/openbank/kyb/infrastructure/rest/KybResource.kt": 15,
    "openbank-lending-service/src/main/kotlin/com/openbank/lending/infrastructure/rest/CustomerCreditJourneyResource.kt": 4,
    "openbank-lending-service/src/main/kotlin/com/openbank/lending/infrastructure/rest/CustomerFinancialHealthResource.kt": 1,
    "openbank-lending-service/src/main/kotlin/com/openbank/lending/infrastructure/rest/CustomerIntakeResource.kt": 2,
    "openbank-lending-service/src/main/kotlin/com/openbank/lending/infrastructure/rest/CustomerQuoteResource.kt": 1,
    "openbank-party-service/src/main/kotlin/com/openbank/party/infrastructure/rest/PartyResource.kt": 3,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/annuity/rest/AnnuityResources.kt": 4,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/annuity/rest/PensionAnnuityProviderResource.kt": 5,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/annuity/rest/PensionAnnuityPurchaseResource.kt": 1,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/authz/ContractAccessGuard.kt": 1,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/exit/rest/ExitResources.kt": 9,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/maintenance/rest/ContractMaintenanceResource.kt": 6,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/onboarding/rest/OnboardingResource.kt": 14,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/onboarding/rest/PensionTransferResource.kt": 5,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/onboarding/rest/TransferInEntryResource.kt": 1,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/rest/IdempotencyReplayFilter.kt": 2,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/rest/PensionContractResource.kt": 6,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/rest/funding/ContractFundingResource.kt": 8,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/rest/statement/AnnualStatementResource.kt": 1,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/simulation/SimulationResource.kt": 1,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/valuation/ContractValuationResource.kt": 2,
    "openbank-pension-service/src/main/kotlin/com/openbank/pension/infrastructure/valuation/OperatorMandateResource.kt": 1,
    "openbank-standing-order-service/src/main/kotlin/com/openbank/standingorder/infrastructure/rest/StandingOrderResource.kt": 3,
    "openbank-wealth-service/src/main/kotlin/com/openbank/wealth/infrastructure/rest/WealthResource.kt": 2,
}

LITERAL = re.compile(r'"' + re.escape(HEADER) + r'"')
CONST_DECL = re.compile(r'const\s+val\s+(\w+)\s*(?::\s*String\s*)?=\s*"' + re.escape(HEADER) + r'"')
PRIMITIVE_PARAM = re.compile(
    r'@HeaderParam\(\s*CustomerContext\.HEADER\s*\)\s*(?:@\w+(?:\([^)]*\))?\s*)*'
    r'((?:(?:private|protected|internal|public|lateinit|override|open|final|val|var)\s+)*)(\w+)\s*:'
)
PROPERTY = re.compile(r'\b(?:val|var)\b')


def is_outbound_client(text: str) -> bool:
    return "@RegisterRestClient" in text and re.search(r'^\s*(?:public\s+)?interface\s', text, re.MULTILINE) is not None


def count_reads(rel: str, text: str, const_names: set[str]) -> int:
    if rel == PRIMITIVE or rel.startswith(EXEMPT_PREFIXES) or is_outbound_client(text):
        return 0
    n = len(LITERAL.findall(text))
    for name in const_names:
        n += len(re.findall(r'(?:@HeaderParam|getHeaderString)\(\s*(?:\w+\.)?' + re.escape(name) + r'\s*\)', text))
    # Per FUNCTION: the variable must reach scope(/resolve( inside the body of the function that
    # declares it, so one correct route cannot cover a sibling that branches on the header by hand.
    # A header bound to a PROPERTY (constructor `val`/`var`, field injection) or declared before the
    # first function is class state, not a route parameter: always a finding, because no single
    # route can be shown to resolve it.
    chunks = function_chunks(text)
    for i, body in enumerate(chunks):
        for mods, var in PRIMITIVE_PARAM.findall(body):
            if (
                i == 0
                or PROPERTY.search(mods)
                or not re.search(r'(?:scope|resolve)\([^)]*\b' + re.escape(var) + r'\b', body)
            ):
                n += 1
    return n


FUN = re.compile(r'\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?\w+\s*\(')


def function_chunks(text: str) -> list[str]:
    """[prefix before the first `fun`] + each `fun` up to the next one (nested lambdas stay inside)."""
    starts = [m.start() for m in FUN.finditer(text)]
    # Chunk 0 is everything before the first `fun` (class header, constructor, fields): never dropped.
    bounds = [0] + starts + [len(text)]
    return [text[a:b] for a, b in itertools.pairwise(bounds)]


def scan(root: pathlib.Path) -> tuple[dict[str, int], int]:
    files = [p for p in gatelib.rglob(root, "*.kt") if "/src/main/" in p.as_posix()]
    texts = {p.relative_to(root).as_posix(): gatelib.read_text(p, errors="replace") for p in files}
    const_names = {m for rel, t in texts.items() if rel != PRIMITIVE and not rel.startswith(EXEMPT_PREFIXES) for m in CONST_DECL.findall(t)}
    found = {rel: c for rel, t in texts.items() if (c := count_reads(rel, t, const_names))}
    return found, len(texts)


def compare(found: dict[str, int], baseline: dict[str, int]) -> list[str]:
    errs = []
    for rel, c in sorted(found.items()):
        b = baseline.get(rel, 0)
        if c > b:
            errs.append(f"NEW: {rel}: {c} direct X-Customer-Party-Id read(s), baseline {b} — "
                        "resolve the caller with CustomerContextResolver.scope(...) (#17843)")
    for rel, b in sorted(baseline.items()):
        c = found.get(rel, 0)
        if c < b:
            errs.append(f"STALE: {rel}: baseline {b}, now {c} — lower the BASELINE entry")
    return errs


def self_test() -> int:
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)

        def put(rel: str, body: str) -> None:
            p = root / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(body)

        put("svc-a/src/main/kotlin/R.kt",
            'class R { companion object { const val H = "X-Customer-Party-Id" }\n'
            '  fun f(@HeaderParam(H) p: UUID?) { if (p != null) check() } }\n')
        put("svc-b/src/main/kotlin/Ok.kt",
            'class Ok { fun f(@HeaderParam(CustomerContext.HEADER) p: UUID?) { ctx.scope(p).requireOwnership(o) } }\n')
        put("svc-c/src/main/kotlin/Bypass.kt",
            'class Bypass { fun f(@HeaderParam(CustomerContext.HEADER) p: UUID?) { if (p != null) check() } }\n')
        # Two routes, one correct: the sibling that never calls scope( must still be a finding.
        # Class-level headers: constructor parameter and field injection, both resolved later.
        put("svc-g/src/main/kotlin/Ctor.kt",
            'class C(@HeaderParam(CustomerContext.HEADER) private val p: UUID?) {\n'
            '  fun a() { ctx.scope(p).requireOwnership(o) }\n}\n')
        put("svc-h/src/main/kotlin/Field.kt",
            'class F {\n  fun a() { ctx.scope(p).requireOwnership(o) }\n'
            '  @HeaderParam(CustomerContext.HEADER) lateinit var p: UUID\n  fun b() { if (::p.isInitialized) check() }\n}\n')
        put("svc-f/src/main/kotlin/Sibling.kt",
            'class S {\n  fun a(@HeaderParam(CustomerContext.HEADER) p: UUID?) { ctx.scope(p).requireOwnership(o) }\n'
            '  fun b(@HeaderParam(CustomerContext.HEADER) p: UUID?) { if (p != null) check() }\n}\n')
        put("svc-d/src/main/kotlin/Client.kt",
            '@RegisterRestClient\ninterface Client { fun g(@HeaderParam("X-Customer-Party-Id") p: String) }\n')
        put("openbank-customer-edge/src/main/kotlin/U.kt", 'const val PARTY_HEADER = "X-Customer-Party-Id"\n')
        put("svc-e/src/test/kotlin/T.kt", 'val h = "X-Customer-Party-Id"\n')
        # The primitive declares `const val HEADER = "X-Customer-Party-Id"`; its name must not turn
        # every correct @HeaderParam(CustomerContext.HEADER) into a finding.
        put(PRIMITIVE, 'object CustomerContext { const val HEADER = "X-Customer-Party-Id" }\n')
        found, _ = scan(root)
        expect = {"svc-a/src/main/kotlin/R.kt": 2, "svc-c/src/main/kotlin/Bypass.kt": 1,
                  "svc-f/src/main/kotlin/Sibling.kt": 1,
                  "svc-g/src/main/kotlin/Ctor.kt": 1, "svc-h/src/main/kotlin/Field.kt": 1}
        ok = found == expect
        # Known-negative for the ratchet: a baselined file must not fail, a lowered one must.
        ok &= compare(found, expect) == []
        ok &= any(e.startswith("STALE") for e in compare({}, expect))
        ok &= any(e.startswith("NEW") for e in compare(found, {}))
        print(f"self-test: found={found} -> {'PASS' if ok else 'FAIL'}")
        return 0 if ok else 2


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--list", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    root = pathlib.Path(a.root).resolve()
    if not (root / "openbank-libs-runtime").is_dir():
        print(f"ERROR: {root} is not the repo root", file=sys.stderr)
        return 2
    found, walked = scan(root)
    gatelib.subjects(walked, "src/main .kt files walked")
    if a.list:
        for rel, c in sorted(found.items()):
            print(f'    "{rel}": {c},')
        return 0
    errs = compare(found, BASELINE)
    for e in errs:
        print(e)
    if not errs:
        print(f"OK: {len(found)} baselined file(s), {sum(found.values())} direct read(s), nothing new")
    return 1 if errs else 0


if __name__ == "__main__":
    sys.exit(main())
