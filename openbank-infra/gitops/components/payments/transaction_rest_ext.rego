# SPDX-License-Identifier: Apache-2.0
# Transaction-service REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with transaction (saga-orchestrator) allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (TransactionResource):
#   transaction.list    — list transactions for an account (resource = "")
#   transaction.search  — BIAN search: IBAN/BBAN/reference/counterparty/amount/date (resource = "")
#   transaction.read    — get transaction by id (#transactionId)
#   transaction.create  — initiate a transaction (resource = "")
#   transaction.reverse — reverse a completed transaction, R-transaction return path (resource = "")
#   transaction.sweep   — identity-merge balance sweep, four-eyes (resource = #request.idempotencyKey)
#   transaction.record  — ADR-0392 record-only: COMPLETED row for a journal the caller already posted (resource = "")
#
# Base rest.rego already grants operator-read-any for *.list / *.read to any HUMAN with
# ROLE_OPERATOR/ROLE_ADMIN — covers transaction.list and transaction.read. This extension
# adds the three verbs the base rule does NOT cover (create/search/reverse are not
# list/read), all gated the same way: HUMAN + ROLE_OPERATOR/ROLE_ADMIN.
#
# ROLE_VIEWER read path: TransactionResource's own RBAC (@RolesAllowed) admits
# ROLE_VIEWER on ALL THREE read endpoints — list, search AND read. Base rest.rego's
# operator-read-any only covers ROLE_OPERATOR/ROLE_ADMIN and only the *.list/*.read verb
# suffix (not *.search), so without an explicit rule here, flipping AUTHZ_ENFORCE would
# silently 403 every viewer list/search/read call that RBAC admits today — a real
# regression a static @Authorize-annotation coverage check cannot see, only caught by
# cross-referencing @RolesAllowed. Strictly read-family; a viewer can never create or
# reverse a transaction (RBAC already excludes ROLE_VIEWER from both write endpoints).
#
# IMPORTANT — no SERVICE principal exists in this fleet's actual token model.
# AuthorizeInterceptor.principalType() (openbank-libs-runtime) classifies every
# non-agent authenticated caller as "HUMAN" — there is no code path that ever sets
# principal.type == "SERVICE" for an OIDC client_credentials caller. Every M2M caller
# of transaction-service uses the openbank-services (account-service, statement-service,
# agent-service) or openbank-edge (customer-edge) Keycloak service-account clients, and
# BOTH are provisioned with realm role ROLE_OPERATOR (see
# openbank-infra/docker/keycloak/realm/openbank-realm.json and
# openbank-infra/gitops/components/keycloak/realm-template.json), not ROLE_SERVICE.
# A rule gated on `input.principal.type == "SERVICE"` would therefore be DEAD CODE for
# every real caller here and enforce mode would silently 403 welcome-bonus grants
# (account-service), customer transfers/pocket-conversions (customer-edge), and
# statement/agent reads the moment AUTHZ_ENFORCE flips — so this extension deliberately
# does NOT add a service-transaction-m2m rule. The one operator-transaction-write rule
# below covers real human operators (admin-ui) and every verified in-repo M2M caller
# identically, because they present the same principal shape today. If a future PR
# introduces a genuine ROLE_SERVICE-bearing client, split this rule then — don't guess
# at it now.
#
# Verified in-repo callers (grep -rn TRANSACTION_SERVICE_URL / configKey =
# "transaction-service" / "transaction-api" across openbank-infra/gitops + service source):
#   - account-service   (TransactionServiceRestClient, openbank-services client): create
#     (grantWelcomeBonus -> POST /api/v1/transactions)
#   - customer-edge     (UpstreamClient, openbank-edge client): create (transfers, pocket
#     conversion/exchange -> POST /api/v1/transactions) + list (GET /api/v1/transactions,
#     ownership already IDOR-checked at the edge before proxying)
#   - statement-service (TransactionRestClient, openbank-services client): search only
#     (GET /api/v1/transactions/search — the booked-entries source, ADR-0035)
#   - agent-service     (TransactionServiceClient, openbank-services client): read + list
#     (GET /transactions/{id}, GET /transactions)
# None of these callers ever invoke transaction.reverse — no in-repo caller reverses a
# transaction over REST today (ADR-0109 R-transaction return path is operator/admin-only
# from the ops console). Left human-only on purpose; do not add a blanket M2M grant for it.
#
# RESIDUAL RISK — shared identity, no per-caller narrowing. Because every M2M caller
# authenticates as principal.type == "HUMAN" with ROLE_OPERATOR (see note above), and
# account-service/statement-service/agent-service all share the SAME Keycloak client
# (openbank-services -> JWT sub "service-account-openbank-services"), OPA cannot
# distinguish "account-service's welcome-bonus credit" from "a real human operator
# clicking initiate in admin-ui" from "statement-service's search" — they are
# indistinguishable principals at this layer. input.principal.id IS actually available
# and could narrow a rule to e.g. id == "service-account-openbank-services", but doing so
# here would not add real isolation: it would still bundle three different services
# (account/statement/agent) under one identity, and excluding real human operators from
# operator-transaction-write is not an option (they must be allowed too). Finer-grained
# per-service M2M identity (separate Keycloak clients per backend service, or mTLS
# workload identity) is a fleet-wide prerequisite this PR does not introduce — tracked
# by the existing gap in issue #395's principal-model discussion, not a new one.

package openbank.rest

import rego.v1

# Human + M2M-presenting-as-human (see note above) operator/admin write path: initiate,
# search and reverse a transaction. Every verified in-repo caller of these three actions
# (admin-ui operators, account-service, customer-edge, statement-service) authenticates
# with ROLE_OPERATOR; ROLE_ADMIN is included for parity with the resource's own
# @RolesAllowed (which already admits ROLE_ADMIN on every endpoint).
allowed_reasons contains "operator-transaction-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action in {
		"transaction.create",
		"transaction.search",
		"transaction.reverse",
	}
}

# Identity-merge sweep (POST /transactions/merge-sweep, ADR-0179, #4754). transaction.sweep is a
# four-eyes verb (rules.yaml four_eyes.verbs); without an allow reason the decision is a deny, which
# carries no response_attributes, so four_eyes_required could never reach AuthorizeInterceptor and
# enforce mode would 403 every sweep. Human-only ON PURPOSE, unlike operator-transaction-write above:
# the shared M2M identities (service-account-openbank-edge / -services) hold ROLE_OPERATOR and would
# match that rule, but no in-repo M2M caller ever sweeps -- the endpoint is operator-console-only.
allowed_reasons contains "operator-transaction-sweep" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action == "transaction.sweep"
}

# Checker side of the transaction four-eyes flow (ApprovalResource, PATCH
# /api/v1/transactions/approvals/{id}; #15748). transaction.approval.decide had NO allow reason
# anywhere — not in this ext, not in the base policy, not in rules.yaml's role_action_matrix —
# while the service runs AUTHZ_ENFORCE=true: flipping AUTHZ_FOUR_EYES_ENFORCE without this door
# would park every flagged maker at 202 and 403 every checker, a jam worse than the gap it
# closes (proven by opa eval on the deployed bundle, AZ-03). Deciding an approval is as
# sensitive as the flagged write it releases (transaction.reverse / transaction.sweep / a
# parked transaction.create), so it is the identical human-operator grant, settlement pattern
# (gen-settlement-opa-bundle.sh operator-settlement-approval-decide). Self-approval is refused
# by the approval store (SelfApprovalNotAllowedException -> 403 via libs-runtime
# SelfApprovalNotAllowedMapper, #1394), not here.
# transaction.approval.read (the queue and one record) is reached by base operator-read-any
# for human operators.
allowed_reasons contains "operator-transaction-approval-decide" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action == "transaction.approval.decide"
}

# The operator-approval queue exposes the maker, the action and the full bound instruction of
# every pending transaction. Base operator-read-any is role-only (its machine admission is
# pinned open in rest_test.rego pending the ADR-0223 D2(b) edge inventory), and both realm M2M
# clients (service-account-openbank-services, service-account-openbank-edge) are classified
# HUMAN with ROLE_OPERATOR in at least one realm, so without this veto they could read the
# queue — and a future matrix grant of the decide action could never be vetoed per-reason
# (matrix-allows is keyed by no reason list; AZ-03). No M2M consumer of either action exists
# (admin-ui's BFF and the federated inbox forward the operator's own token). Identity, never
# principal.type, decides (AZ-02). Settlement pattern, both queue actions.
prohibited if {
	machine_grant_ok
	input.action in {"transaction.approval.read", "transaction.approval.decide"}
}

# Read-only viewer path (see note above) — RBAC already admits ROLE_VIEWER on
# list/search/read; enforce must not silently disable it. Never create/reverse.
allowed_reasons contains "viewer-transaction-read" if {
	input.principal.type == "HUMAN"
	"ROLE_VIEWER" in input.principal.roles
	input.action in {
		"transaction.list",
		"transaction.search",
		"transaction.read",
	}
}

# #10486 batch 1 — per-service machine identities. Each caller below now mints its bearer from
# its OWN Keycloak client (named oidc-client `m2m`), whose service account holds realm role
# ROLE_API only. The matrix grants ROLE_API nothing, and operator-transaction-write above needs
# ROLE_OPERATOR/ROLE_ADMIN, so the rule for a principal is its WHOLE grant here: the narrowest
# action that caller's live code path actually invokes, and nothing else.
# TransactionResource.initiateTransaction admits ROLE_API at the RBAC layer for these callers
# (RBAC runs before OPA); every OTHER ROLE_API holder reaches OPA and is denied unless its own
# identity rule fires (transaction_rest_ext_test.rego: test_other_role_api_sa_may_not_create).
#   account-service        TransactionServiceRestClient.initiate      welcome-bonus credit
#   sdd-service            TransactionServiceClient.initiateTransaction SDD collection settlement
#   standing-order-service TransactionServiceClient.initiate          DOMESTIC/INTERNAL execution
#   lending-service        TransactionServiceRestClient.initiate      borrower credit / debit
#   sepa-payment           TransactionServiceClient.initiateTransaction SCT settlement leg
#   sepa-payment           TransactionServiceClient.reverseTransaction  R-transaction return
allowed_reasons contains "service-account-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-account")
	input.action == "transaction.create"
}

allowed_reasons contains "service-sdd-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-sdd")
	input.action == "transaction.create"
}

allowed_reasons contains "service-standing-order-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-standing-order")
	input.action == "transaction.create"
}

allowed_reasons contains "service-lending-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-lending")
	input.action == "transaction.create"
}

allowed_reasons contains "service-sepa-payment-transaction-write" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-sepa-payment")
	input.action in {"transaction.create", "transaction.reverse"}
}

# #10486 batch 2 — four more callers of initiateTransaction, same shape as batch 1 above: each
# principal carries ROLE_API only and its rule is its WHOLE grant here, transaction.create.
#   domestic-payment (SettlementAdapter, named OidcClient `m2m`)       domestic settlement booking
#   sepa-instant     (TransactionServiceClient, named oidc-client `m2m`) SCT Inst settlement booking
#   swift-service    (TransactionServiceClient, named oidc-client `m2m`) MT103 settlement booking
#   interest-service (TransactionServiceClient, named oidc-client `ledger`) withholding-tax remittance
allowed_reasons contains "service-domestic-payment-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-domestic-payment")
	input.action == "transaction.create"
}

allowed_reasons contains "service-sepa-instant-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-sepa-instant")
	input.action == "transaction.create"
}

allowed_reasons contains "service-swift-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-swift")
	input.action == "transaction.create"
}

allowed_reasons contains "service-interest-transaction-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-interest")
	input.action == "transaction.create"
}

# #10486 batch 5 — per-service machine identities for the transaction READS that used to ride the
# shared openbank-services principal's ROLE_OPERATOR (base operator-read-any). TransactionResource's
# RBAC already admits ROLE_API on list/search/read, so OPA is the only thing between these reads and
# every other ROLE_API service account: each rule is its principal's whole read grant.
#   party-service TransactionServiceRestClient GET /transactions?accountId= (GDPR Art. 15) transaction.list
allowed_reasons contains "service-party-transaction-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-party")
	input.action == "transaction.list"
}

# #10486 batch 7 — three more read identities, same shape as the party rule above.
#   statement-service TransactionRestClient.search GET /transactions/search (booked entries, ADR-0035) transaction.search
#   agent-service     TransactionServiceClient      GET /transactions, /transactions/{id}              transaction.list, transaction.read
#   mcp-service       TransactionServiceClient      GET /transactions?accountId=                       transaction.list
# agent-service and mcp-service are AI-agent runtimes. Their machine identity reaches only what an
# agents.yaml charter can already call: agent-service's list_transactions/get_transaction tools map
# to query.ledger.readonly (compliance-officer, ui-assistant), mcp-service's list_transactions to
# query.transaction.readonly (mcp-anonymous). The charter gate refuses every other agent before the
# REST call is made; this rule is the upstream's half of the same boundary.
allowed_reasons contains "service-statement-transaction-search" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-statement")
	input.action == "transaction.search"
}

# AIS transaction history (#15016): psd2-service searches one account at a time, after the consent
# check for that account. Search only; it never records, reverses or initiates.
allowed_reasons contains "service-psd2-transaction-search" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-psd2")
	input.action == "transaction.search"
}

# swift-service AccountDebitAdapter GET /transactions/search?accountId= (#15724): before a held MT103 is
# booked as sent, the service looks for a debit already made by hand.
allowed_reasons contains "service-swift-transaction-search" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-swift")
	input.action == "transaction.search"
}

allowed_reasons contains "service-agent-transaction-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-agent")
	input.action in {"transaction.list", "transaction.read"}
}

allowed_reasons contains "service-mcp-transaction-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-mcp")
	input.action == "transaction.list"
}

# ADR-0392 (#17821) — record-only transactions. A producer that posts a customer-pocket journal
# itself (interest capitalization, billing fees, factoring advances and collections) records it here; the operation posts nothing and
# refuses a journal the ledger cannot confirm. Granted to the named producer identities ONLY:
# never the shared openbank-services / openbank-edge clients (ADR-0223 matrix-grant caution: they
# hold ROLE_OPERATOR, which is why this is a distinct action and not transaction.create), never a
# human operator, never the customer edge. RecordOnlyTransactionResource independently derives the
# producer from the verified client id and 403s any other client, so this rule and the code agree.
#   interest-service RecordOnlyTransactionClient (#17822) capitalization journals  transaction.record
#   billing-service  RecordOnlyTransactionClient (#17823) fee journals             transaction.record
#   factoring        TransactionClient      advance credits, collection debits     transaction.record
#     (openbank-factoring-service is in this tree; this slice keeps it off money_path_services)
# settlement-service is deliberately NOT granted (deferred to #17837): its single journal carries
# two customer pockets (payer DEBIT, payee CREDIT) under one transactionId, which record-only's
# one-id-per-record rule cannot express until a per-leg id scheme exists.
record_only_producer_accounts := {
	"service-account-openbank-interest",
	"service-account-openbank-billing",
	"service-account-openbank-factoring",
}

allowed_reasons contains "service-record-only-producer" if {
	input.principal.type == "HUMAN"
	input.action == "transaction.record"
	some account in record_only_producer_accounts
	machine_named(account)
}
