# SPDX-License-Identifier: Apache-2.0
# Ledger REST extension — general-ledger allow reasons (ADR-0034 Phase 5, issue #266).
# ledger-service is the bank's double-entry book of record — the single most sensitive
# write target in the fleet. Every write action below is deny-by-default until an
# explicit reason below (or in base rest.rego) fires; no blanket SERVICE allow.
# Ledger-service REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with ledger-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (LedgerResource / YearCloseResource / ControlAccountResource /
# FxRevaluationResource) — all @Authorize action strings verified against the real
# source, not guessed:
#   ledger.list     — list journal entries (LedgerResource)
#   ledger.read     — journal/trial-balance/sub-ledger-balance/control-account reads
#   ledger.create   — POST a balanced journal entry (LedgerResource.postJournal).
#   ledger.close.draft — create/refresh a period or fiscal-year close DRAFT; human-only
#                      because its recorded principal becomes maker evidence.
#   ledger.close.inspect — read the attested, immutable FROZEN trial balance of a closed period
#                      (GET /api/v1/ledger/periods/{type}/{date}/frozen-trial-balance). Its own
#                      action so a filing service can be granted exactly this read and no other
#                      (ADR-0337, #12496). Not a read/list verb on purpose: the base *-read-any
#                      rules never match it, so every holder is named below.
#   ledger.reverse  — reverse a posted journal entry (#journalId)
#   ledger.approve  — attest a DRAFT year-close (#fiscalYear) — a statutory close,
#                      not a routine posting; kept operator-only, no M2M path.
#   ledger.trigger  — run the daily FX revaluation (ops/backfill only)
#   ledger.replay   — re-emit historical AccountBookedChanged for a window (ops recovery,
#                      #860); posts no journal, re-drives the book of record's own events.
#
# Base rest.rego's operator-read-any / compliance-read-any only cover HUMAN
# ROLE_OPERATOR/ROLE_ADMIN/ROLE_COMPLIANCE on *.read + *.list — but every ledger read
# endpoint's own @RolesAllowed ALSO admits ROLE_VIEWER and ROLE_AUDITOR (financial-control
# evidence access, locked by LedgerSecurityContractTest). Neither role has a base rest.rego
# read rule (VIEWER's only base coverage is party-self-service, which needs a matching
# resource id — not applicable to ledger's non-party-scoped reads; AUDITOR has no base rule
# at all). Enforcing without an explicit grant here would silently 403 every currently-RBAC-
# permitted viewer/auditor read — the domestic-payment OPA-enforce work (ADR-0034 Phase 5,
# issue #266) hit the identical gap for ROLE_VIEWER and named it explicitly; ledger adds
# ROLE_AUDITOR to the same fix since its read roles include auditor too.

# ── #3734 (2026-08-05): service-account exclusion + edge write prohibition ──────────────
# The two operator rules above were role-only, and rules.yaml's role_action_matrix grants
# ledger.create/reverse/trigger/replay to ROLE_OPERATOR. Both realm M2M clients carry that
# role and are HUMAN-classified, so the customer-facing edge identity
# (service-account-openbank-edge) was admitted to the book-of-record's writes — post/reverse
# a journal, re-run an FX revaluation — via base matrix-allows, and to year-close attestation
# via operator-year-close-attest (whose own comment says no SERVICE principal must EVER
# reach it). Fleet caller audit: no ledgerServiceUrl exists anywhere in customer-edge — the
# edge has NO ledger caller at all; the legitimate M2M writers (transaction/lending/
# settlement via the shared client) keep their identity-scoped service-ledger-post /
# service-ledger-reverse rules below. The exclusion on the operator rules closes the
# role-only path for ALL service accounts; the prohibition below vetoes the edge on every
# ledger write at the allow head, beating the matrix grant the exclusion cannot reach.
# Edge-scoped rather than all-service-accounts because the shared client IS a legitimate
# writer here (interest #3698 could prohibit all service-accounts; ledger cannot).
#
# ledger.approve is in the prohibition even though the matrix does not grant it: the veto is
# cheap, and no future matrix edit must ever hand the edge a statutory close event.

package openbank.rest

import rego.v1

allowed_reasons contains "viewer-auditor-ledger-read" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_VIEWER", "ROLE_AUDITOR"}
	role in input.principal.roles
	some verb in {"list", "read"}
	endswith(input.action, sprintf(".%v", [verb]))
}

# Every ledger read endpoint's own @RolesAllowed also admits ROLE_SERVICE directly (not
# just via the money-path write grants below) — verified in-repo M2M read callers:
#   - balance-service (LedgerTrialBalanceClient): GET /api/v1/journals/trial-balance
#     (ADR-0039 Phase A deposit-control reconciliation) -> ledger.read.
#   - finrep-service (LedgerRestClient): calls GET /api/v1/ledger/trial-balance, which
#     does NOT match any @Path on this service today (LedgerResource's trial-balance is
#     under /api/v1/journals, YearCloseResource's is under /api/v1/ledger/close) — a
#     pre-existing routing defect, independent of authz, flagged in this PR's "Residual
#     risk" and NOT fixed here (out of scope for a security-only change). Granted anyway
#     since the intent is clearly ledger.read and fixing the route later must not also
#     require an OPA change.
#   - agent-service's AI_AGENT reads (listJournals/trialBalance) go through
#     agent-charter-allows in base rest.rego, not this identity-gated rule.
#   - security-scanner only probes /q/health/ready (unauthenticated, no @Authorize path).
#
# NOTE (found via PR #403 / rules.yaml: authz_policy): AuthorizeInterceptor never emits
# principal.type == "SERVICE" — M2M callers authenticate with a Keycloak client_credentials
# JWT, which the interceptor classifies as HUMAN, and no realm client is ever granted
# ROLE_SERVICE. A rule gated on `principal.type == "SERVICE"` is structurally unreachable
# dead code. Every verified M2M caller below (balance-service, transaction-service,
# lending-service, settlement-service) shares ONE Keycloak confidential client,
# `openbank-services` (ADR-0104 D3), so its client_credentials token's
# principal.id is deterministically "service-account-openbank-services" (Keycloak's
# service-account-<clientId> convention). Gating on HUMAN + ROLE_OPERATOR alone would be
# unsafe (real operator/admin staff also carry ROLE_OPERATOR); gate on identity instead.
allowed_reasons contains "service-ledger-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	some verb in {"list", "read"}
	endswith(input.action, sprintf(".%v", [verb]))
}

# ── ledger.close.inspect: the frozen statutory trial balance (ADR-0337, #12496) ─────────────
# Same audience the endpoint had while it was ledger.read, spelled out because no base rule
# reaches a non-read verb: staff with a read role (operator-read-any + viewer-auditor-ledger-read
# admitted them before), and the shared openbank-services client, which finrep-service's
# LedgerRestClient uses for its FINREP/COREP renders (service-ledger-read admitted it before).
# Staff only — a service-account holding ROLE_OPERATOR or ROLE_VIEWER is NOT staff here; the
# machine callers are named by identity, one rule each.
allowed_reasons contains "ledger-close-inspect-read" if {
	input.principal.type == "HUMAN"
	not startswith(object.get(input.principal, "id", ""), "service-account-")
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_VIEWER", "ROLE_AUDITOR"}
	role in input.principal.roles
	input.action == "ledger.close.inspect"
}

allowed_reasons contains "service-ledger-close-inspect" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action == "ledger.close.inspect"
}

# Operators and admins may perform routine ledger writes. Close DRAFT creation has a
# separate human-only reason below because the recorded principal is maker evidence.
allowed_reasons contains "operator-ledger-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action in {"ledger.create", "ledger.reverse", "ledger.trigger", "ledger.replay"}
}

# Period and fiscal-year close DRAFT creation is a maker action. It must never inherit the
# service-ledger-post exception for ledger.create: a service-account maker makes the later
# four-eyes comparison technically distinct but evidentially meaningless.
allowed_reasons contains "operator-ledger-close-draft" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action == "ledger.close.draft"
}

# #12906: journal-approval queue reads and checker decisions are human-only. The
# explicit machine veto is required for reads because base operator-read-any would
# otherwise admit a client_credentials principal carrying ROLE_OPERATOR.
allowed_reasons contains "operator-journal-approval" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action in {"ledger.approval.read", "ledger.approval.decide"}
}

prohibited if {
	principal_is_machine
	input.action in {"ledger.approval.read", "ledger.approval.decide"}
}

# Year-close attestation (ledger.approve) is deliberately its OWN rule, not folded into
# operator-ledger-write above: it is a statutory close event (ADR-0078 D5), not a routine
# posting, and unlike create/reverse it must NEVER be reachable by any SERVICE principal —
# no in-repo caller invokes it (it's an operator/admin console-only action) and none ever
# should, since attesting is a human sign-off by design (four-eyes on the maker/attestor
# pair is enforced in-service, see YearCloseResource's draftedBy/attestedBy check).
allowed_reasons contains "operator-year-close-attest" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action == "ledger.approve"
}

# M2M callers that post a balanced journal entry (ledger.create) — verified against
# each caller's actual RestClient interface, not assumed from the money-path shape:
#   - transaction-service (LedgerRestClient): postJournal + reverseJournal — the payment
#     saga posts on settlement and reverses on a failed/compensated leg.
#   - lending-service (LedgerRestClient): postJournal only — loan disbursal/repayment/
#     write-off journals; lending never reverses a ledger entry itself (a lending
#     correction is a new offsetting journal, not a ledger.reverse call — no reverseJournal
#     method exists on its client).
#   - settlement-service (LedgerRestClient, configKey "ledger-api"): postJournal only —
#     the Temporal settlement workflow's ledger-booking activity; no reverse call exists
#     on its client either.
# Deliberately narrow: only these three services have a verified in-repo RestClient call
# to a ledger write endpoint. Gated on identity (see service-ledger-read's note above,
# PR #403 / rules.yaml: authz_policy) — principal.type == "SERVICE" never fires.
# transaction-service, lending-service and settlement-service ALL share the single
# `openbank-services` Keycloak client (verified: each service's application.yaml /
# ADR-0104 D3 pilot note in oidc-externalsecrets.yaml), so OPA cannot distinguish WHICH
# of the three is calling — a single identity-gated allow-rule per action is therefore
# the finest grain achievable today, not a deliberately loose grant (see PR "Residual
# risk").
allowed_reasons contains "service-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action == "ledger.create"
}

# #10486 step 1 — interest-service's OWN machine identity. Its capitalization journal (DEBIT
# interest expense / CREDIT deposit-control / CREDIT withholding-tax payable) is posted by
# LedgerRestClient through the named oidc-client `ledger`, i.e. Keycloak client
# `openbank-interest`, whose service account carries ROLE_API only. This rule is the ONLY
# thing that lets that principal write: exactly ledger.create, nothing else (no reverse, no
# trigger/replay/approve/close.draft). LedgerResource.postJournal admits ROLE_API at the RBAC
# layer for this caller; every OTHER ROLE_API holder still reaches OPA and is denied here unless
# its own identity rule fires — the identity gate is what keeps that RBAC widening narrow
# (ledger_rest_ext_test.rego: test_other_role_api_service_account_may_not_create).
allowed_reasons contains "service-interest-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-interest")
	input.action == "ledger.create"
}

# #10486 batch 1 — per-service machine identities posting journals. Same shape as
# service-interest-ledger-post above: each principal carries ROLE_API only, and its rule is its
# WHOLE grant here — exactly ledger.create, never reverse/trigger/replay/approve/close.draft.
#   lending-service  (LedgerRestClient, named oidc-client `m2m`): disbursement/repayment journals
#   clearing-service (ClearingLedgerRestClient, named oidc-client `m2m`): ADR-0281 net settlement
allowed_reasons contains "service-lending-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-lending")
	input.action == "ledger.create"
}

# Dedicated fee posting never grants the generic journal actions.
billing_fee_machine if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	machine_named("service-account-openbank-billing")
	"ROLE_API" in input.principal.roles
}

allowed_reasons contains "service-ledger-billing-fee" if {
	input.action == "ledger.billing.fee"
	billing_fee_machine
}

prohibited if {
	input.action == "ledger.billing.fee"
	not billing_fee_machine
}

# ── ledger.close.participate: day-close participation reports (ADR-0342 D2, #13167) ─────────
# PUT /api/v1/ledger/accounting-days/{date}/participants/{participant} authorizes as its OWN
# action, never ledger.create, so reporting a day does not need (or grant) a journal-create grant.
# Each machine account may report for exactly ONE participant: the typed ledger resource's id
# is the participant name from the path, and the use case additionally checks the verified caller against
# openbank.ledger.close.participants.<name>.principal. A new participant adds one map entry here
# and its test; nothing else reaches this action (no staff role, no shared client).
close_participant_accounts := {
	"service-account-openbank-interest": "interest",
	"service-account-openbank-lending": "lending",
	# Billing's close report remains separate from its dedicated fee action. It holds
	# no generic ledger.create on its own identity (#13709 review).
	"service-account-openbank-billing": "billing",
	# treasury reports on the same identity it posts journals with (service-treasury-ledger-post);
	# this entry adds only the report for its own participant (#13167).
	"service-account-openbank-treasury": "treasury",
}

allowed_reasons contains "service-close-participation" if {
	input.principal.type == "HUMAN"
	input.action == "ledger.close.participate"
	some account, participant in close_participant_accounts
	machine_named(account)
	input.resource.type == "ledger"
	input.resource.id == participant
}

# ── ledger.restriction.apply: shared account-restriction projection (ADR-0397) ──
# PUT /api/v1/ledger/restrictions/{restrictionId} enrolls an account into the posting fence.
# Its own action, never ledger.create. ADR-0397 D5's single machine exception: the restriction
# owner, legal-process-service, projects a restriction revision already confirmed under four eyes
# in its own domain (maker != checker, no machine confirmer). Identity-pinned to the dedicated
# Keycloak client `openbank-legal-process` (ROLE_API only): no staff role, not the shared
# openbank-services client, no other service account. The ledger's RevisionGuard refuses anything
# older than what it holds. Admitting any further machine identity requires amending the ADR.
allowed_reasons contains "service-legal-process-restriction-apply" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-legal-process")
	input.action == "ledger.restriction.apply"
}

# ── ledger.restriction.inspect / .permit / .revoke: Balance-funded permits (ADR-0397 D2) ──
# GET  /api/v1/ledger/restrictions/accounts/{accountId}            -> ledger.restriction.inspect
# POST /api/v1/ledger/restrictions/permits                         -> ledger.restriction.permit
# POST /api/v1/ledger/restrictions/permits/{transactionId}/revocation -> ledger.restriction.revoke
# Balance decides HOW MUCH may leave an attached pocket and asks the ledger for a single-use permit
# bound to that exact posting (LedgerRestrictionPermitClient, named oidc-client
# `ledger-restriction`, Keycloak client `openbank-balance`, ROLE_API only). Identity-pinned: no
# staff role, not the shared openbank-services client, no other service account. Never
# ledger.restriction.apply (the restriction owner's projection, above) and never ledger.create.
allowed_reasons contains "service-balance-restriction-permit" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-balance")
	input.action in {"ledger.restriction.inspect", "ledger.restriction.permit", "ledger.restriction.revoke"}
}

# Factoring (sandbox) posts balanced funding and collection journals on its own Keycloak client
# `openbank-factoring` and reads a journal back -> ledger.create + ledger.read. Never reverse, list,
# trigger, replay, approve or close.
# LIMITATION: the grant is per action, not per account or journal, because the OPA input does not
# carry them. ledger-service must narrow it before factoring handles any real receivable.
allowed_reasons contains "service-factoring-ledger-write" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-factoring")
	input.action in {"ledger.create", "ledger.read"}
}

allowed_reasons contains "service-clearing-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-clearing")
	input.action == "ledger.create"
}

# #10486 batch 2 — transaction-service and settlement-service on their own identities.
#   transaction-service (LedgerRestClient, named oidc-client `m2m`): postJournal on settlement and
#     reverseJournal on a failed/compensated leg -> ledger.create + ledger.reverse. The ONLY
#     per-service identity granted ledger.reverse; LedgerResource.reverseJournal admits ROLE_API
#     at the RBAC layer for it and every other ROLE_API holder is denied here.
#   settlement-service (LedgerRestClient, named oidc-client `m2m`): postJournal (the settlement
#     workflow's booking activity) plus getJournalsByTransaction (LedgerJournalLookupAdapter's
#     already-posted check) -> ledger.create + ledger.read. Never reverse.
allowed_reasons contains "service-transaction-ledger-write" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-transaction")
	input.action in {"ledger.create", "ledger.reverse"}
}

# Record-only producers delegate the already-posted journal check to transaction-service.
# Its own M2M identity therefore needs exactly ledger.read, never ledger.list or another write.
allowed_reasons contains "service-transaction-record-only-ledger-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-transaction")
	input.action == "ledger.read"
}

allowed_reasons contains "service-settlement-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-settlement")
	input.action in {"ledger.create", "ledger.read"}
}

# ADR-0315 — treasury-service on its own identity (named oidc-client `m2m`, Keycloak client
# `openbank-treasury`, ROLE_API only). It posts the settlement, maturity and reversal journals of a
# money-market deal -> ledger.create: a reversal is an offsetting journal it posts itself
# (idempotency key treasury:<dealId>:reversed), so it never needs ledger.reverse.
allowed_reasons contains "service-treasury-ledger-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-treasury")
	input.action == "ledger.create"
}

# #14058 — synthetic seed identity for the account-overview k6 journey fixture (ADR-0252).
# One deterministic seed posting (DEBIT 1001 Nostro / CREDIT 2100 <fixture account>) is posted
# through Keycloak client `openbank-synthetic-ledger-seed`, whose service account carries ROLE_API
# (postJournal's @RolesAllowed requires ROLE_API or ROLE_OPERATOR). This rule is its WHOLE grant:
# exactly ledger.create, never reverse/trigger/replay/approve/close.draft — same shape as
# service-interest-ledger-post. The synthetic taint must arrive on the x-openbank-synthetic header
# and survive the CDI suspend boundary (#14059); ledger's own application.yaml adds the principal
# to OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS so postJournal accepts it as a trusted synthetic source.
# Seed-only: it must never need ledger.reverse — a fixture reset is a new offsetting journal.
allowed_reasons contains "synthetic-ledger-seed-post" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-synthetic-ledger-seed")
	input.action == "ledger.create"
}

# Nostro reconciliation (ADR-0315, #10896): treasury reads the journals of one statement date
# (GET /api/v1/journals -> ledger.list) and the trial balance (GET /api/v1/journals/trial-balance
# -> ledger.read) to compare the nostro GL against the correspondent's camt.053. Read-only; it
# never posts a reconciling entry.
# The transfer canary reader can request only the fixture-specific proof.
allowed_reasons contains "synthetic-transfer-journal-proof" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-synthetic-transfer-verifier")
	"ROLE_API" in input.principal.roles
	input.action == "ledger.synthetic-transfer.prove"
}

allowed_reasons contains "service-treasury-ledger-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-treasury")
	input.action in {"ledger.list", "ledger.read"}
}

# Only transaction-service's client exposes a reverseJournal call. lending-service and
# settlement-service have NO reverseJournal method on their ledger RestClients — granting
# ledger.reverse to every caller sharing the openbank-services identity would open the one
# truly destructive ledger write (undoing a posted, book-of-record journal entry) beyond
# what's verified. Kept as its own reason (not merged into service-ledger-post) so the
# audit trail (`decision_reason`) distinguishes a posted-journal M2M call from a reversal
# one, even though both currently require the same shared identity (OPA cannot narrow
# further than "some caller holding the openbank-services service-account token" — see
# PR "Residual risk").
allowed_reasons contains "service-ledger-reverse" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action == "ledger.reverse"
}

# ledger.trigger (FX revaluation) and ledger.approve (year-close attest) have NO in-repo
# M2M caller — the FX revaluation is scheduled in-process (FxRevaluationScheduler) and the
# ops/backfill re-run endpoint is operator-only; year-close attestation is a human sign-off
# by design (see operator-year-close-attest above). Neither gets a service-* rule: an
# un-mapped SERVICE call to either 403s, by design (deny-by-default, no rule added).

prohibited if {
	machine_named("service-account-openbank-edge")
	input.action in {"ledger.create", "ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"}
}
