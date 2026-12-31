#!/usr/bin/env python3
"""openapi-enum-domain-drift gate — does a spec enum still match the Kotlin enum behind it?

The axis nothing else watches. `oasdiff` (the api-contract gate, ADR-0048) compares a spec to
its own PREVIOUS version, never to the implementation, so a spec enum that was hand-written once
and never re-checked drifts silently and forever. openbank-kyc-service published
`[IDENTITY, SANCTIONS, PEP, ADVERSE_MEDIA, SOURCE_OF_FUNDS]` against a domain
`CheckType { IDENTITY, ADDRESS, PEP_SCREENING, SANCTIONS_SCREENING, ADVERSE_MEDIA }` from the day
the file was written: three names misspelled, one real check unpublished, and one value
(`SOURCE_OF_FUNDS`) that has never existed in the code at all (#5895). Everything was green the
whole time, because nothing compared the two documents.

## How a spec enum is paired with a Kotlin enum

There is no declaration linking them, so pairing is by VALUE OVERLAP, not by name — a spec enum
is rarely named after the class, and matching on names would find almost nothing:

  * collect every `enum:` value-set in the service's openapi.yaml,
  * collect every `enum class X { A, B, C }` value-set in that service's src/main,
  * pair a spec set with a Kotlin set when they share at least MIN_OVERLAP of the smaller set,
  * report a pairing whose sets are NOT equal.

Overlap, not equality, is what makes the check able to fire: an enum that agrees perfectly pairs
and passes, and one that has drifted still overlaps enough to be recognised as the same concept.
An unpaired spec enum is NOT a finding — plenty are free-form vocabularies with no Kotlin type
(sort orders, filter keywords), and reporting those would bury the real ones.

## What this gate CANNOT see (measured 2026-09-01, #5962)

Two blind spots, both structural. Neither produces a finding, so the gate's silence about them
is not evidence — they are recorded here so the next reader does not mistake a green run for a
census.

1. **Pairing is thresholded, so the WORST drift is the most invisible.** The more a spec enum has
   drifted from its Kotlin enum, the less it overlaps, and below MIN_OVERLAP it is not reported
   as drift — it is simply not paired, and an unpaired spec enum is not a finding. Measured by
   re-running this gate with MIN_OVERLAP lowered to 0.10 and changing nothing else: the fleet goes
   from `17 paired enum(s) drift, all 17 baselined; no new drift` to **six additional pairings**,
   none of which any run of this gate has ever mentioned — `openbank-account-service` AccountType
   (spec advertises ESCROW and LOAN, which have never existed, and omits all five GL_*/NOSTRO
   values), `openbank-dispute-service` DisputeType (three invented names against five real ones —
   exactly the #5895 shape this gate was built for), `openbank-campaign-service` StepResolution,
   `openbank-lending-service` CollateralStatus, `openbank-sepa-instant` SctInstStatus and
   `openbank-swift-service` SwiftStatus. Raising the threshold is NOT the fix: the last two of
   those six are MIS-pairings against the shared four-eyes vocabulary, see 2.

2. **(FIXED, #7984) `kotlin_enums()` used to walk only the SERVICE's own src/main**, so a spec
   enum backed by a shared `openbank-libs-*` enum could never pair, however far it drifted — 21
   spec enums were in that state (the seven `[PENDING, APPROVED, REJECTED, EXECUTED]` four-eyes
   status enums backed by libs-domain's `ApprovalStatus` the clearest). The scan now merges
   `libs_enums()` under every service's own enums (service-local wins a name collision), which
   surfaced one REAL drift invisible until then (lending's origination-state list carrying three
   invented values) and three coincidental customer-edge mis-pairings, all baselined with
   reasons. What remains true: **pairing is by value overlap, so a large shared enum with a
   coincidental 2-value overlap can still mis-pair** — name-based pairing (spec schema name ↔
   enum class name) is the better shape and is deliberately NOT done here; it needs the spec
   extractor to keep names, a bigger change than the blind-spot fix.

## Ratchet, not a wall

Existing drift is baselined in BASELINE below with the issue that owns it; a NEW drift fails.
A baseline entry that no longer drifts also fails, so the list cannot outlive its justification
(the KNOWN_UNCOVERED shape used by check-pact-provider-replay.py).

Run `--self-test` to falsify it: it feeds the matcher the cases it MUST flag and the ones it
MUST NOT, so the gate is not merely unfalsified-green.

Usage:
    check-openapi-enum-vs-domain.py [--enforce] [--self-test]
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gatelib  # noqa: E402  (path shim above must run first)

# Share this fraction of the LARGER of the two sets, and at least MIN_SHARED values, to be
# considered the same vocabulary. Two calibration points, both pinned by the self-test:
#   * 0.4 rather than 0.5, because the #5895 drift the gate exists for shares exactly 2 of 5
#     values (IDENTITY, ADVERSE_MEDIA) — at 0.5 the gate is green about its own motivating
#     defect. Raising it back turns that case red rather than turning the gate quietly blind.
#   * the LARGER set as denominator rather than the smaller, because the smaller one lets a
#     long unrelated vocabulary that happens to contain two familiar names (2 of 8) pair with a
#     5-value domain enum and be reported as drift.
MIN_OVERLAP = 0.4
MIN_SHARED = 2

# Spec-vs-domain drift that exists today, each with the issue that owns it.
# Format: "<service>:<sorted spec values>" -> reason
BASELINE: dict[str, str] = {
    # NOT drift (#16140, measured). The held-instruction create/evaluate bodies accept only the
    # RELEASABLE kinds: BusinessSigningResource.heldKind and ApprovalRequest's init both refuse
    # PAYEE_ADD / PAYEE_REMOVE / POLICY_CHANGE, which have their own endpoints. The response
    # schema publishes all six as x-extensible-enum. The spec is a deliberate subset.
    "openbank-delegation-service:PAYMENT,SDD_MANDATE,STANDING_ORDER":
        "#16140 — NOT drift: request bodies serve only ApprovalKind.releasable (heldKind).",
    # NOT drift (#16140, measured): NONE is the wire form of a leg with no stub (null StubType),
    # read and written by treasury LegWireJackson (NO_STUB) — the same shape as MISSING below.
    "openbank-treasury-service:LONG_FINAL,LONG_INITIAL,NONE,SHORT_FINAL,SHORT_INITIAL":
        "#16140 — NOT drift: NONE is the wire form of a null StubType (LegWireJackson.NO_STUB).",
    # NOT drift — the wire spelling of an ABSENT value (ADR-0344 D4). A stored cash-flow row whose
    # floating rate is not known yet has no rate source: `rateSource` is null in the domain, exactly
    # as libs-finance's own `ProjectedCashFlow.rateSource`, and is published and stored as MISSING
    # (treasury `RateSourceWire`). MISSING is not a source a rate can come from, so it is not a
    # value of libs-finance's `RateSource`; the spec is right to carry it.
    "openbank-treasury-service:FIXED,MISSING,OBSERVED,PROJECTED,RATE_UNTIL_FIRST_FIXING":
        "ADR-0344 D4 — cash-flow `rateSource`: NOT drift. MISSING is the wire form of no rate yet "
        "(null RateSource), treasury RateSourceWire.",
    # MIS-PAIRINGS (ADR-0352, #668): the product IR `Cadence` (libs-domain com.openbank.libs.product.ir,
    # DAILY..ON_EVENT) is a product-behaviour vocabulary consumed by no customer-edge endpoint. These
    # three customer-edge enums (a standing-order frequency, a savings-goal frequency and a deposit
    # interest-payment frequency) share 3-4 calendar words with it; they model other concepts.
    "openbank-customer-edge:ANNUALLY,BIWEEKLY,DAILY,MONTHLY,ONCE,QUARTERLY,WEEKLY":
        "#668 — mis-pairing: a payment frequency vs the product IR Cadence.",
    "openbank-customer-edge:ANNUALLY,MONTHLY,QUARTERLY":
        "#668 — mis-pairing: a three-value frequency vs the product IR Cadence.",
    "openbank-customer-edge:ANNUAL,AT_MATURITY,MONTHLY,QUARTERLY,SEMI_ANNUAL":
        "#668 — mis-pairing: a deposit interest-payment frequency vs the product IR Cadence.",
    # ADR-0344 D1: treasury's leg `Frequency` is libs-finance's frequency vocabulary
    # (`com.openbank.libs.finance.schedule.Frequency`, a sealed class parsed from exactly these names,
    # not a Kotlin enum), so the gate finds no enum to pair it with and falls back to the product IR
    # Cadence it shares calendar words with.
    "openbank-treasury-service:ANNUAL,DAILY,MONTHLY,ONCE,QUARTERLY,SEMI_ANNUAL,WEEKLY":
        "ADR-0344 D1 — mis-pairing: a leg frequency (libs-finance Frequency names) vs the product IR Cadence.",
    # Intentional closed subset (#20857). LifecycleReceipt rejects APPROVED in its
    # constructor. A positive vote without the operation cannot be returned as success.
    # OperatorLifecycleTest exercises this boundary for the shared account/card contract.
    "openbank-account-service:EXECUTED,PENDING,REJECTED":
        "#20857 — a lifecycle receipt can acknowledge a proposal, rejection or execution.",
    "openbank-card-issuance-service:EXECUTED,PENDING,REJECTED":
        "#20857 — the shared lifecycle receipt accepts no intermediate positive vote.",
    # NOT drift — a DELIBERATE SUBSET, kept baselined with the reason corrected (#5962). The
    # values are the `channel` of the app-interaction attribution response
    # (GET /api/v1/campaigns/interactions/{interactionRef}/attribution), which resolves ONLY an
    # attributable app placement. `PanacheSendLogRepository.attributionForAppInteraction` queries
    #     "id = ?1 and partyId = ?2 and channel in (?3, ?4) and outcome = ?5"
    # with Channel.PUSH and Channel.BANNER, so EMAIL is unreturnable by construction and
    # publishing it would advertise a value the endpoint cannot produce. Independent witness, not
    # the same code re-read: the two DB CHECK constraints disagree ON PURPOSE — V11 constrains the
    # send log to ('EMAIL','PUSH','BANNER') while V12's engagement projection constrains
    # `channel` to ('PUSH','BANNER'), the narrower set this enum matches exactly. The gate pairs a
    # placement-scoped enum with the full Channel enum and cannot see the restriction.
    # NOT drift — a DELIBERATE SUBSET (ADR-0392, #17821). The record-only request `type` accepts
    # only the TransactionType values some producer may record (RecordOnlyProducer.allowedTypes);
    # TRANSFER and ADJUSTMENT are never recordable (settlement deferred, #17837; CREDIT and DEBIT belong
    # to factoring alone), and each producer is further bound to its own subset (422). The gate cannot see that restriction.
    "openbank-transaction-service:CREDIT,DEBIT,FEE,INTEREST,REVERSAL":
        "ADR-0392 — record-only `type`: deliberate subset of TransactionType (RECORDABLE_TYPES); "
        "the other values are refused by the operation.",
    "openbank-campaign-service:BANNER,PUSH":
        "#5962 — attribution response `channel`: NOT drift. A deliberate subset of Channel; the "
        "attribution query filters `channel in (PUSH, BANNER)`, so EMAIL is unreturnable.",
    # NOT drift — a DELIBERATE SUBSET (#5962). Delegation lifecycle approvals persist ONLY
    # PROPOSED/REJECTED/EXECUTED: decide is atomic (DelegationLifecycleApprovalService
    # PERSISTED_STATES), so the shared ProposalState's transient APPROVED would claim a decision
    # without the side effect, and no withdraw operation exists (WITHDRAWN unreachable).
    "openbank-delegation-service:EXECUTED,PROPOSED,REJECTED":
        "#5962 — lifecycle approval state: deliberate subset of libs ProposalState; decide is "
        "atomic, APPROVED/WITHDRAWN are unpersistable by construction.",
    "openbank-lending-service:EXECUTED,PROPOSED,REJECTED":
        "#8896 — Czech credit policy revisions deliberately expose a subset of ProposalState. "
        "V33 allows only PROPOSED, EXECUTED and REJECTED, and the response rejects all other states.",
    # NOT drift — a DELIBERATE SUBSET (ADR-0353 D4). fraud-service's verdict is the shared
    # openbank-libs-fincrime `FraudVerdict`, whose UNKNOWN is what a CONSUMER reads when an answer
    # cannot be parsed (#4403). fraud-service never renders it (`RuleHit` rejects it) and never emits
    # it (`toResponse` fails closed), so the spec is right to omit it.
    "openbank-fraud-service:ALLOW,CHALLENGE,DECLINE,REVIEW":
        "ADR-0353 D4 — fraud verdict: NOT drift. UNKNOWN is consumer-only; RuleHit and the score "
        "response refuse it, so the endpoint cannot produce it.",
    # MIS-PAIRINGS, surfaced when the scan began including openbank-libs-* (#7984): three
    # customer-edge spec enums clear the threshold against shared libs enums on 2-3 coincidental
    # values. FAILED/PENDING (a screening verdict vs OutboxStatus), APPROVED/REJECTED (a task
    # lifecycle vs ApprovalStatus) and PENDING/SENT/FAILED (a payment status vs OutboxStatus) are
    # overlaps of vocabulary, not identity — the same shape as the pid-service entries below.
    # MIS-PAIRINGS from the card scheme ports (ADR-0283 phase 2, #8810). Same class as the three
    # below: shared libs enums clearing the overlap threshold against customer-edge spec enums that
    # model a different concept. `CardScheme` is which network ADAPTER answered a capability call
    # (VISA | MASTERCARD | SIMULATOR); the spec enum is which brand a card CARRIES, so it has no
    # SIMULATOR and never will — publishing one would advertise a card brand that does not exist.
    # `NetworkTokenStatus` pairs twice on ACTIVE/SUSPENDED alone, against a card-token lifecycle and
    # a party lifecycle. Neither is drift, and reconciling either would mean changing a customer
    # spec to match an enum it does not serve.
    "openbank-customer-edge:ACTIVE,EXPIRED,PENDING_SCA,REJECTED,REVOKED,SUPERSEDED":
        "#16996 — PSD2 consent status overlaps the MCP connection enum. Consent has its own "
        "approval, rejection and supersession lifecycle.",
    "openbank-customer-edge:ACTIVE,EXPIRED,PAID,PROCESSING,REJECTED":
        "#16996 — nearby-pay session status overlaps the MCP connection enum. Payment "
        "processing, payment and rejection belong to the session lifecycle.",
    "openbank-customer-edge:MASTERCARD,VISA":
        "#8810 — mis-pairing: card BRAND on the card resource vs libs CardScheme, which names the "
        "answering ADAPTER and carries SIMULATOR by design.",
    "openbank-customer-edge:ACTIVE,CANCELLED,EXPIRED,PENDING_CONFIRMATION,SUSPENDED":
        "#8810 — mis-pairing: a card-token lifecycle shares ACTIVE/SUSPENDED with libs "
        "NetworkTokenStatus.",
    "openbank-customer-edge:ACTIVE,CLOSED,MERGED,PENDING_KYC,SUSPENDED":
        "#8810 — mis-pairing: a party lifecycle shares ACTIVE/SUSPENDED with libs "
        "NetworkTokenStatus.",
    # MIS-PAIRING (#11017): lending's credit-risk insight `engineOutcome` is a read-model STRING
    # (CreditRiskInsightService, with UNEVALUATED meaning "the engine never ran"), not the libs
    # DecisionOutcome.Credit envelope enum. A DecisionRecord exists only once a decision was made,
    # so UNEVALUATED can never be one of its outcomes; the two share the three verdict names only.
    "openbank-lending-service:APPROVE,DECLINE,REFER,UNEVALUATED":
        "#11017 — mis-pairing: lending insight engineOutcome (incl. UNEVALUATED) vs libs "
        "DecisionOutcome.Credit, which records only decisions actually made.",
    "openbank-customer-edge:FAILED,MANUAL_REVIEW,PASSED,PENDING":
        "#7984 — mis-pairing: screening verdict shares FAILED/PENDING with libs OutboxStatus.",
    "openbank-customer-edge:APPROVED,EXPIRED,IN_PROGRESS,NOT_STARTED,REJECTED":
        "#7984 — mis-pairing: task lifecycle shares APPROVED/REJECTED with libs ApprovalStatus.",
    "openbank-customer-edge:ACKNOWLEDGED,COMPLETED,FAILED,PENDING,REJECTED,SENT,VALIDATED":
        "#7984 — mis-pairing: payment status shares FAILED/PENDING/SENT with libs OutboxStatus.",
    # MIS-PAIRING (#18769): Account.status mirrors account-service's account lifecycle, including
    # FROZEN/CLOSED. CustomerProtectionStatus is the independent protected-account projection
    # (ACTIVE/PENDING/ENDING/NONE); the two vocabularies share only ACTIVE/PENDING.
    "openbank-customer-edge:ACTIVE,CLOSED,FROZEN,PENDING":
        "#18769 — mis-pairing: Account.status shares ACTIVE/PENDING with CustomerProtectionStatus.",
    # MIS-PAIRING (#15737): the domestic-submission lookup's `approvalStatus` is relayed verbatim
    # from delegation-service's `receipt.status` (CustomerEdgeResource, a String), whose source is
    # delegation's own `ApprovalStatus` in domain/model/BusinessSigning.kt — the spec lists exactly
    # those seven values. The gate pairs it with libs-domain's four-eyes `ApprovalStatus`
    # (PENDING/APPROVED/REJECTED/EXECUTED) on the shared names alone.
    "openbank-customer-edge:APPROVED,AWAITING_INITIATOR,EXPIRED,PENDING,REJECTED,RELEASED,RELEASE_FAILED":
        "#15737 — mis-pairing: relays delegation-service ApprovalStatus (BusinessSigning.kt), not "
        "libs-domain ApprovalStatus; shares PENDING/APPROVED/REJECTED only.",
    # NOT drift — a DELIBERATE SUBSET, kept baselined with the reason corrected (#5962). The
    # values are `RecordDecisionRequest.decision`, and a signer decides SIGNED or DECLINED;
    # PENDING is the state a signer starts in, never one they can submit.
    # `SignatureCeremony.recordDecision` enforces exactly that:
    #     require(decision == SignerStatus.SIGNED || decision == SignerStatus.DECLINED)
    # so publishing PENDING would advertise a value the domain rejects by construction. The
    # gate pairs a request enum with the full lifecycle enum and cannot see the restriction.
    "openbank-document-service:DECLINED,SIGNED":
        "#5962 — RecordDecisionRequest.decision: NOT drift. A deliberate subset of SignerStatus; "
        "recordDecision `require`s SIGNED or DECLINED, so PENDING is unsubmittable by design.",
    # NOT drift — a DELIBERATE SUBSET, kept baselined with the reason corrected (#5962). The
    # values are the `{to}` path parameter of POST /accounting-days/{businessDate}/transitions/{to},
    # and OPEN is not a reachable transition TARGET: a day is created in OPEN by a different
    # endpoint, and `AccountingDay.canTransitionTo` is
    #     next.ordinal == ordinal + 1
    # which OPEN (ordinal 0) can never satisfy — there is deliberately no reopen (ADR-0207 D2/D3;
    # a day corrected after cutoff is corrected forward). Publishing OPEN here would advertise a
    # transition that always answers 409, so the reason as first written asked for a regression.
    # The response schemas that DO carry a whole-lifecycle status already publish all four.
    "openbank-ledger-service:CUTOFF,LOCKED,TIED_OUT":
        "#5962 — transitionAccountingDay `{to}`: NOT drift. A deliberate subset of "
        "AccountingDayStatus; OPEN is unreachable as a transition target (no reopen, ADR-0207).",
    # REMOVED 2026-09-03 (#7984): `openbank-lending-service:APPROVED,EXECUTED,PENDING,REJECTED` —
    # with the libs scan merged in, that quartet EXACTLY matches libs-domain's ApprovalStatus
    # (the ADR-0155 four-eyes vocabulary it was always meant to publish), so it no longer drifts.
    # The stale-entry check below enforces the removal.
    # NOT drift — a DELIBERATE SUBSET, reason measured 2026-09-13 (#5962; it used to say only
    # "ambiguous"). The values are `PackActivationView.state`, typed as libs ProposalState
    # (PROPOSED, APPROVED, REJECTED, WITHDRAWN, EXECUTED). CompliancePackActivationService persists
    # PROPOSED on propose and, in decide, either `approve(...).markExecuted(...)` (EXECUTED) or
    # `reject(...)` (REJECTED); no path anywhere in the service sets WITHDRAWN, so the spec is
    # right not to publish it. APPROVED is only ever transient in memory, so publishing it is a
    # harmless superset on a response, not a value a client can be refused for.
    "openbank-lending-service:APPROVED,EXECUTED,PROPOSED,REJECTED":
        "#5962 — PackActivationView.state: NOT drift. A deliberate subset of libs ProposalState; "
        "no compliance-pack activation path sets WITHDRAWN (propose/decide persist PROPOSED, "
        "EXECUTED or REJECTED only).",
    # NOT drift, and the earlier reason here was WRONG in the dangerous direction (#5962). It said
    # APPROVED/PROPOSED/REJECTED "have never existed in the code" and asked for a spec correction
    # dropping them — which would have removed working API vocabulary from a money-path contract.
    #
    # They are accepted filter inputs, and they are TRANSLATED rather than ignored. The parameter is
    # the `status` query filter of listRecentApplications, whose repository does:
    #     mapStatusFilter(status) = OriginationState.entries.firstOrNull { it.name == status }
    #         ?: LegacyOriginationMigration.mapLegacyStatus(status, wasSubmitted = true)
    #         ?: throw IllegalArgumentException("Unknown application status: $status")
    # and `mapLegacyStatus` maps PROPOSED -> SUBMITTED, APPROVED -> OFFERED, REJECTED -> DECLINED
    # (MAPPABLE_LEGACY_STATUSES, libs-domain). So a client sending APPROVED gets the OFFERED rows,
    # not an empty list and not a 400 — the spec's own description says the legacy names "remain
    # accepted ... for compatibility; retired rows were migrated by V9", and the code agrees.
    #
    # The gate pairs a FILTER vocabulary (canonical states + the retired names still honoured) with
    # the canonical enum alone, and cannot see the translation layer. Deliberate superset, same
    # class as the campaign/document/ledger entries above.
    #
    # What IS still open, and is not this gate's question: whether the legacy vocabulary should be
    # retired from the filter now that V9 has migrated the rows. That is an API-deprecation decision
    # for the lending owner, and until it is made the spec is correct to publish what the endpoint
    # accepts.
    "openbank-lending-service:APPROVED,ASSESSMENT,AWAITING_SIGNATURE,DECISION_PENDING,DECLINED,DISBURSED,DOCS_REQUIRED,DRAFT,EXPIRED,FOUR_EYES,KYC_PENDING,OFFERED,PROPOSED,READY_TO_DISBURSE,REFLECTION_PERIOD,REJECTED,SIGNED,SUBMITTED,WITHDRAWN":
        "#5962 — listRecentApplications `status`: NOT drift. A deliberate superset of "
        "OriginationState; PROPOSED/APPROVED/REJECTED are retired names the repository still "
        "translates via LegacyOriginationMigration.mapLegacyStatus, so they return rows.",
    # REMOVED 2026-09-13 (#5962): `openbank-pid-service:INDIVIDUAL,LEGAL_ENTITY,SOLE_TRADER`. Its
    # precondition ("fix the schema first") had already been met — CreatePartyRequest's properties
    # now match the Kotlin DTO — so only the enum was left, and it is corrected to the domain's
    # NATURAL_PERSON (PartyType, the DTO default, and the DB CHECK). The stale-entry check enforces
    # the removal.
    # NOT drift — a DELIBERATE SUBSET (#5962). TransitionStatusRequest.targetStatus publishes
    # every status `SepaPayment.canTransitionTo` can reach; RECEIVED is the entry state and is
    # the target of no transition, so it is absent here while present on the read filter, which
    # pairs exactly with the domain enum and is therefore no longer baselined at all.
    "openbank-sepa-payment:CANCELLED,COMPLETED,PROCESSING,REJECTED,RETURNED,VALIDATED":
        "#5962 — targetStatus: deliberate subset of SepaPaymentStatus; RECEIVED is unreachable "
        "as a transition target (SepaPayment.canTransitionTo).",
    # NOT drift — a DELIBERATE SUBSET, reason corrected (#5962). `CloseFailure.reason` can never
    # be NOT_VIABLE: a debris account is SKIPPED, never FAILED (#862), on BOTH orchestrator paths
    # since the per-pocket read gained the same guard the account-level read already had. So
    # publishing NOT_VIABLE would advertise a value this schema cannot carry, which is the
    # opposite of the fix the old reason ("undeclared NOT_VIABLE") invited. The gate pairs a
    # failure-record enum with the full reason enum and cannot see the restriction.
    "openbank-statement-service:RECONCILIATION,UNKNOWN,UPSTREAM":
        "#5962 — CloseFailure.reason: NOT drift. A deliberate subset of CloseFailureReason; "
        "NOT_VIABLE is skipped rather than recorded, on both paths, so no CloseFailure can carry it.",
    # NOT drift — the frozen v1 response/request vocabulary. CZ_TERRORISTS is deliberately served
    # only by the parallel v3 operations; the complete eight-value enum pairs exactly and needs no
    # exception. The v1 resource independently enforces the same seven-value allow-list (#10760).
    "openbank-sanctions-service:CNB_DOMESTIC,EU_CONSOLIDATED,FATF_HIGH_RISK,HM_TREASURY,OFAC_SDN,PEP_GLOBAL,UN_CONSOLIDATED":
        "#10760 — v1 SanctionsListType: deliberate compatibility subset; CZ_TERRORISTS is v3-only.",
    # NOT drift — the frozen v1 response vocabulary (#15752). The v2 contract (2.0.0) publishes
    # the complete IncidentCategory (incl. OPERATIONAL_OUTAGE) and pairs exactly; the v1
    # LegacyIctIncident response keeps the pre-#15752 eleven-value enum because the v1 resource
    # maps the new category to OTHER for backward compatibility, so v1 clients never receive a
    # value they do not know. Same shape as the sanctions v1 SanctionsListType entry above.
    "openbank-security-scanner:AUTHENTICITY,AVAILABILITY,CONFIDENTIALITY,DATA_BREACH,DDOS,INSIDER_THREAT,INTEGRITY,OTHER,RANSOMWARE,SUPPLY_CHAIN,UNAUTHORIZED_ACCESS":
        "#15752 — v1 LegacyIctIncident.category: deliberate compatibility subset; "
        "OPERATIONAL_OUTAGE is v2-only, v1 maps it to OTHER.",
}

SPEC_ENUM_INLINE = re.compile(r"enum:\s*\[([^\]]*)\]")
# A block enum runs until a line that is neither an item nor a COMMENT. The comment clause is
# load-bearing: without it the run ends at the first `#` inside the block, the parser reports
# only the values above it, and the gate invents drift that does not exist — openbank-campaign
# SendOutcome declares all ten values with three explanatory comments between them, and was
# read as five and baselined as real drift (#5962). It is also a false-NEGATIVE generator:
# a genuinely undeclared value sitting below a comment is simply not seen.
SPEC_ENUM_BLOCK = re.compile(
    r"enum:[ \t]*\n((?:[ \t]*(?:-[ \t]*\S+|#[^\n]*)[ \t]*\n)+)"
)
# Only the enum HEADER is matched by regex; what follows the name — an optional primary
# constructor `(...)`, which may nest parens and carry string literals, then an optional
# `: Supertype` — is walked by `_enum_bodies`. A regex that allowed only `: Supertype` there
# skipped every constructor enum (aml `HoldDisposition(val status: AmlCaseStatus)`), and a
# naive `\([^)]*\)` stops at the first `)` of a nested default argument.
KOTLIN_ENUM_HEAD = re.compile(r"\benum\s+class\s+(\w+)")
BLOCK_ITEM = re.compile(r"^[ \t]*-[ \t]*[\"\']?([A-Za-z0-9_]+)[\"\']?[ \t]*$", re.M)
# A constant is the leading identifier of a member; the rest of a member may be a constructor
# call (`ACTIVE("active")`) or an override block, and must not be mined for tokens. A member may
# also carry its own annotation (`@Deprecated("...") LEGACY,`) before the identifier — skipped
# here, not matched as part of it, run AFTER string literals are blanked so an annotation's
# `(...)` argument list can't itself hide a stray `)` that would break the skip.
MEMBER = re.compile(r"^\s*(?:@\w+(?:\([^)]*\))?\s*)*([A-Z][A-Z0-9_]*)\s*(?:\(|$)")
LINE_COMMENT = re.compile(r"//[^\n]*")
BLOCK_COMMENT = re.compile(r"/\*.*?\*/", re.S)
STRING_LITERAL = re.compile(r'"(?:[^"\\]|\\.)*"')
VALUE = re.compile(r"[A-Z][A-Z0-9_]*")


def _spec_values(raw: str) -> frozenset[str]:
    """Values of an inline YAML flow sequence: `enum: [A, B, C]`, quotes optional."""
    return frozenset(
        v.strip().strip("\"'")
        for v in raw.split(",")
        if VALUE.fullmatch(v.strip().strip("\"'"))
    )


def _kotlin_values(body: str) -> frozenset[str]:
    """Constants of a Kotlin enum body.

    Comments are stripped FIRST. Without that the extractor mines ordinary KDoc prose for
    capitalised tokens and invents constants — a first cut of this gate reported
    `spec omits ['A', 'ADR', 'D1', 'NOT', 'OUTCOME']` across a dozen services, all of it words
    out of doc comments. A drift gate whose findings are mostly noise gets baselined wholesale
    and then protects nothing, so this is load-bearing, not tidiness.
    Only the part before a `;` is constants; anything after it is ordinary class body.

    String literals are blanked before that `;` split, too — a `@Deprecated("...; ...")`
    message containing a semicolon otherwise truncates the constant list right there, silently
    dropping every member after it. That is exactly how this gate went blind to
    `SettlementStatus.LEDGER_REVERSED` (issue #6208): the deprecation message read "Never
    produced; the stub...", the real `;` inside it looked like the constants/methods boundary,
    and the enum's actual last member never got extracted — reported as "the code does not
    have" a value the code plainly declares.
    """
    body = STRING_LITERAL.sub('""', body)
    body = LINE_COMMENT.sub("", BLOCK_COMMENT.sub("", body))
    constants = body.split(";", 1)[0]
    out = set()
    for member in constants.split(","):
        m = MEMBER.match(member)
        if m:
            out.add(m.group(1))
    return frozenset(out)


def spec_enums(text: str) -> set[frozenset[str]]:
    out: set[frozenset[str]] = set()
    for m in SPEC_ENUM_INLINE.finditer(text):
        vals = _spec_values(m.group(1))
        if len(vals) >= 2:
            out.add(vals)
    for m in SPEC_ENUM_BLOCK.finditer(text):
        vals = frozenset(v for v in BLOCK_ITEM.findall(m.group(1)) if VALUE.fullmatch(v))
        if len(vals) >= 2:
            out.add(vals)
    return out


def _skip_balanced(text: str, i: int) -> int:
    """`text[i]` is `(`; return the index just past its matching `)`, or -1 if unbalanced.
    String and char literals are skipped so a `)` inside `")"` does not close the list."""
    depth = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c in "\"'":
            i += 1
            while i < n and text[i] != c:
                i += 2 if text[i] == "\\" else 1
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return -1


def _enum_bodies(text: str) -> list[tuple[str, str]]:
    """(name, body) of every `enum class` in `text`; body is the text between `{` and `}`."""
    out: list[tuple[str, str]] = []
    for m in KOTLIN_ENUM_HEAD.finditer(text):
        i = m.end()
        while i < len(text) and text[i].isspace():
            i += 1
        if i < len(text) and text[i] == "(":
            i = _skip_balanced(text, i)
            if i < 0:
                continue
        brace = text.find("{", i)
        if brace < 0:
            continue
        between = text[i:brace].strip()
        if between and not between.startswith(":"):
            continue  # not an enum declaration shape we understand; skip rather than guess
        end = text.find("}", brace)
        if end < 0:
            continue
        out.append((m.group(1), text[brace + 1 : end]))
    return out


def kotlin_enums(root: Path) -> dict[str, frozenset[str]]:
    out: dict[str, frozenset[str]] = {}
    for kt in sorted(root.rglob("*.kt")):
        for name, body in _enum_bodies(kt.read_text(encoding="utf-8", errors="replace")):
            vals = _kotlin_values(body)
            if len(vals) >= 2:
                out[name] = vals
    return out


def best_match(
    spec: frozenset[str], domain: dict[str, frozenset[str]]
) -> tuple[str, frozenset[str]] | None:
    """The Kotlin enum sharing the most values with `spec`, if it clears MIN_OVERLAP."""
    best: tuple[str, frozenset[str]] | None = None
    best_n = 0
    best_size = 0
    for name, vals in domain.items():
        # An exact vocabulary is authoritative. Without this fast path, declaration order can
        # make a shorter enum (for example PocketStatus) tie with a longer superset
        # (AccountStatus) and be reported as drift even though its real domain enum matches.
        if vals == spec:
            return name, vals
        n = len(spec & vals)
        # Tie-break on the CLOSER size, not insertion order (#7984): with the libs scan merged
        # in, a spec subset like {DECLINED, SIGNED} overlaps its real enum (SignerStatus, 2/3)
        # exactly as much as a large unrelated one (OriginationState, 2/16). Taking the first
        # in iteration order let the 16-value enum win the tie and then fail the threshold,
        # un-pairing a deliberate-subset baseline entry. The nearer-sized enum is the better
        # candidate for "the same vocabulary".
        size = max(len(spec), len(vals))
        if (n, -size) > (best_n, -best_size):
            best, best_n, best_size = (name, vals), n, size
    if best is None or best_n < MIN_SHARED or best_n < MIN_OVERLAP * max(len(spec), len(best[1])):
        return None
    return best


def libs_enums(repo: Path) -> dict[str, frozenset[str]]:
    """Enums declared in the shared `openbank-libs-*` modules.

    #7984: `kotlin_enums()` used to walk only the service's OWN src/main, so a spec enum backed
    by a shared libs enum (e.g. libs-domain's `ApprovalStatus`, behind seven services' four-eyes
    status enums) could never pair, however far it drifted — one value added to a shared enum
    silently drifted every consuming spec at once with no signal. The domain side of the
    comparison is shared, so the scan root must be too.
    """
    out: dict[str, frozenset[str]] = {}
    for libs_src in sorted(repo.glob("openbank-libs-*/src/main/kotlin")):
        out.update(kotlin_enums(libs_src))
    return out


def scan(repo: Path) -> tuple[list[tuple[str, str, frozenset[str], str, frozenset[str]]], int]:
    """Findings, and the number of spec-enum/Kotlin-enum PAIRINGS examined.

    The subject count is pairings, not specs: a glob that still finds 50 specs while the Kotlin
    source root has moved would pair nothing and report every one of them clean.
    """
    findings = []
    pairings = 0
    libs = libs_enums(repo)
    for spec in sorted(repo.glob("openbank-*/src/main/resources/openapi.yaml")):
        service = spec.parts[len(repo.parts)]
        src = repo / service / "src" / "main" / "kotlin"
        if not src.is_dir():
            continue
        # Service-local enums WIN on a name collision with libs: the service's own declaration
        # is what its handlers actually reference; the libs entry under the same name is what
        # other services see.
        domain = {**libs, **kotlin_enums(src)}
        if not domain:
            continue
        for values in spec_enums(spec.read_text(encoding="utf-8", errors="replace")):
            match = best_match(values, domain)
            if match is None:
                continue
            pairings += 1
            if match[1] == values:
                continue
            findings.append((service, str(spec.relative_to(repo)), values, match[0], match[1]))
    return findings, pairings


def key(service: str, values: frozenset[str]) -> str:
    return f"{service}:{','.join(sorted(values))}"


def self_test() -> int:
    """Feed the matcher what it MUST flag and what it MUST NOT. A gate that has only ever
    passed is unfalsified — every case below is the negative one for some part of the logic."""
    domain = {
        "CheckType": frozenset({"IDENTITY", "ADDRESS", "PEP_SCREENING", "SANCTIONS_SCREENING", "ADVERSE_MEDIA"}),
        "CaseStatus": frozenset({"OPEN", "UNDER_REVIEW", "APPROVED", "REJECTED"}),
        # Inserted BEFORE LifecycleStatus so the tie-break case below is lost if insertion
        # order decides: a 16-value enum sharing exactly two values with it (the #7984 shape —
        # a libs enum tying a service-local one on overlap count).
        "HugeUnrelatedStatus": frozenset({"ACTIVE", "DORMANT"} | {f"S{i}" for i in range(14)}),
        "LifecycleStatus": frozenset({"ACTIVE", "DORMANT", "FROZEN", "CLOSED"}),
        "PocketStatus": frozenset({"ACTIVE", "FROZEN", "CLOSED"}),
    }
    cases: list[tuple[str, frozenset[str], bool]] = [
        # (name, spec values, must be reported as drift)
        ("the real #5895 drift is flagged",
         frozenset({"IDENTITY", "SANCTIONS", "PEP", "ADVERSE_MEDIA", "SOURCE_OF_FUNDS"}), True),
        ("an exactly-matching enum is NOT flagged", domain["CheckType"], False),
        ("a single phantom added value is flagged",
         domain["CheckType"] | {"SOURCE_OF_FUNDS"}, True),
        ("a single omitted value is flagged", domain["CheckType"] - {"ADDRESS"}, True),
        ("an unrelated free-form vocabulary is NOT flagged (no pairing at all)",
         frozenset({"ASC", "DESC"}), False),
        ("a vocabulary overlapping by ONE value out of many does not pair",
         frozenset({"IDENTITY", "AAA", "BBB", "CCC", "DDD", "EEE"}), False),
        ("two shared values out of eight is coincidence, not the same vocabulary",
         frozenset({"IDENTITY", "ADDRESS", "AAA", "BBB", "CCC", "DDD", "EEE", "FFF"}), False),
        ("a different domain enum in the same service pairs with ITS OWN match",
         domain["CaseStatus"], False),
        ("an exact enum wins over an earlier overlapping superset",
         domain["PocketStatus"], False),
        ("drift in the second enum is still found",
         frozenset({"OPEN", "UNDER_REVIEW", "APPROVED", "DECLINED"}), True),
        # #7984: a subset tying two enums on overlap COUNT must pair the nearer-sized one —
        # {ACTIVE, DORMANT} ties LifecycleStatus (2/4) and HugeUnrelatedStatus (2/16), and the
        # huge one is inserted FIRST, so insertion order alone would pair it and then fail the
        # threshold, un-pairing a real subset. Flagged=True because the subset genuinely drifts
        # from LifecycleStatus (omits FROZEN/CLOSED); the point is it pairs AT ALL.
        ("a subset tying on count pairs the nearer-sized enum, not the first one",
         frozenset({"ACTIVE", "DORMANT"}), True),
    ]
    failures = 0
    for name, values, must_flag in cases:
        match = best_match(values, domain)
        flagged = match is not None and match[1] != values
        if flagged != must_flag:
            print(f"  FAIL  {name}: expected flagged={must_flag}, got {flagged} (match={match})")
            failures += 1
        else:
            print(f"  ok    {name}")

    # The extractors, against the shapes that made a first cut of this gate report noise.
    parser_cases: list[tuple[str, frozenset[str], frozenset[str]]] = [
        ("a plain Kotlin enum body", _kotlin_values("IDENTITY, ADDRESS, PEP_SCREENING"),
         frozenset({"IDENTITY", "ADDRESS", "PEP_SCREENING"})),
        ("KDoc prose in the body is not a constant",
         _kotlin_values("/** A hit MUST NOT auto-reject (ADR-0116 D1). */\n    PASSED,\n    FAILED"),
         frozenset({"PASSED", "FAILED"})),
        ("a line comment in the body is not a constant",
         _kotlin_values("ACTIVE, // NOT the same as OPEN\n    CLOSED"),
         frozenset({"ACTIVE", "CLOSED"})),
        ("constructor arguments are not constants",
         _kotlin_values('SEPA("sepa"), SWIFT("swift")'), frozenset({"SEPA", "SWIFT"})),
        ("members after the `;` are not constants",
         _kotlin_values("OPEN, CLOSED;\n    fun isOPEN() = this == OPEN"),
         frozenset({"OPEN", "CLOSED"})),
        ("a `;` inside a string literal (e.g. a @Deprecated message) does not truncate the "
         "constant list — issue #6208",
         _kotlin_values('OPEN,\n    @Deprecated("Never produced; see OPEN instead")\n    CLOSED,'),
         frozenset({"OPEN", "CLOSED"})),
        ("lowercase tokens are not constants", _kotlin_values("identity, address"), frozenset()),
        ("an inline spec enum", _spec_values("IDENTITY, ADDRESS"),
         frozenset({"IDENTITY", "ADDRESS"})),
        ("a quoted inline spec enum", _spec_values("'OPEN', \"CLOSED\""),
         frozenset({"OPEN", "CLOSED"})),
    ]
    for name, got, want in parser_cases:
        if got != want:
            print(f"  FAIL  {name}: got {sorted(got)}, want {sorted(want)}")
            failures += 1
        else:
            print(f"  ok    {name}")

    # Enum DECLARATIONS, not just bodies. A primary constructor sits between the name and `{`;
    # a header parser that only allows `: Supertype` there skips the whole enum, and the spec
    # enum it serves then falls back to a wrong best-overlap pairing — the aml
    # `HoldDisposition(val status: AmlCaseStatus)` shape, which made #16107 report a false drift.
    def _decl(text: str) -> dict[str, frozenset[str]]:
        return {n: _kotlin_values(b) for n, b in _enum_bodies(text)}

    decl_cases: list[tuple[str, dict[str, frozenset[str]], dict[str, frozenset[str]]]] = [
        ("an enum with a primary constructor is read",
         _decl("enum class HoldDisposition(val status: AmlCaseStatus) {\n"
               "    RELEASE(AmlCaseStatus.CLEARED),\n    BLOCK(AmlCaseStatus.CONFIRMED);\n}"),
         {"HoldDisposition": frozenset({"RELEASE", "BLOCK"})}),
        ("nested parens in the constructor (a default argument that is a call) are read",
         _decl('enum class Kind(val code: String = listOf("a", ")").first(), val n: Int = max(1, 2))'
               ' : Marker {\n    ALPHA("x"),\n    BETA("y");\n}\n'
               "enum class Next { ONE, TWO }"),
         {"Kind": frozenset({"ALPHA", "BETA"}), "Next": frozenset({"ONE", "TWO"})}),
        ("a supertype-only header is still read",
         _decl("enum class S : Marker { A1, B1 }"), {"S": frozenset({"A1", "B1"})}),
    ]
    for name, got, want in decl_cases:
        if got != want:
            print(f"  FAIL  {name}: got {got}, want {want}")
            failures += 1
        else:
            print(f"  ok    {name}")

    # ...and a constructor enum, once read, is still compared: a spec that drifts from it
    # must be reported, not silently paired elsewhere.
    ctor_domain = _decl(
        "enum class ScreeningDecision(val terminal: Boolean = check(listOf(1))) {\n"
        "    CLEAR(true), REVIEW(false), BLOCK(true);\n}"
    )
    m = best_match(frozenset({"CLEAR", "BLOCK", "ESCALATE"}), ctor_domain)
    if m is None or m[0] != "ScreeningDecision" or m[1] == frozenset({"CLEAR", "BLOCK", "ESCALATE"}):
        print(f"  FAIL  a mismatched spec vs a constructor enum is still reported: {m}")
        failures += 1
    else:
        print("  ok    a mismatched spec vs a constructor enum is still reported")

    block = spec_enums("        enum:\n          - OPEN\n          - CLOSED\n")
    if block != {frozenset({"OPEN", "CLOSED"})}:
        print(f"  FAIL  a block-style spec enum: {block}")
        failures += 1
    else:
        print("  ok    a block-style spec enum")

    # A COMMENT INSIDE THE BLOCK must not end it. This is the case that was wrong in production:
    # the campaign spec declares ten SendOutcome values with explanatory comments between them,
    # the parser stopped at the first `#`, saw five, and the gate reported drift that did not
    # exist — which was then baselined as real (#5962). The truncation cuts both ways: a value
    # genuinely missing from the spec, sitting below a comment, would not be seen at all.
    commented = spec_enums(
        "        enum:\n"
        "          - OPEN\n"
        "          # why the next one exists\n"
        "          - CLOSED\n"
        "          - PENDING\n"
    )
    if commented != {frozenset({"OPEN", "CLOSED", "PENDING"})}:
        print(f"  FAIL  a block enum interrupted by a comment: {commented}")
        failures += 1
    else:
        print("  ok    a block enum interrupted by a comment")

    print("self-test: " + ("FAILED" if failures else "passed"))
    return 1 if failures else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--repo", default=".")
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    repo = Path(args.repo).resolve()
    level = "error" if args.enforce else "warning"
    findings, pairings = scan(repo)
    gatelib.subjects(pairings, "spec-enum/domain-enum pairing(s)")
    seen = set()
    new = 0

    for service, rel, values, kt_name, kt_values in findings:
        k = key(service, values)
        seen.add(k)
        if k in BASELINE:
            continue
        new += 1
        missing = sorted(kt_values - values)
        phantom = sorted(values - kt_values)
        print(
            f"::{level} file={rel}::openapi enum drifts from the domain enum "
            f"`{kt_name}` it serves: spec omits {missing or 'nothing'}, "
            f"spec advertises values the code does not have: {phantom or 'none'}. "
            f"Reconcile the two, or (if the spec is right) rename the Kotlin enum."
        )

    stale = sorted(set(BASELINE) - seen)
    for k in stale:
        print(
            f"::{level}::openapi-enum drift baseline entry `{k}` no longer drifts — "
            f"drop it from BASELINE in {Path(__file__).name}."
        )

    if not new and not stale:
        print(
            f"openapi-enum-domain-drift: {len(findings)} paired enum(s) drift, "
            f"all {len(BASELINE)} baselined; no new drift."
        )
        return 0
    return 1 if args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
