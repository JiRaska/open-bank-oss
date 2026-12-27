# SPDX-License-Identifier: Apache-2.0
# Account-service REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with account-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (AccountResource / AuthorizationResource):
#   account.create      — open a new account (POST)
#   account.read         — get by id/iban, balance, pockets, pockets/resolve, authorizations list/check
#   account.list         — list accounts for a party
#   account.search        — trigram IBAN search
#   account.update        — pocket add/close, savings-goal set/clear
#   account.close         — close an account
#   account.freeze         — freeze an account (four-eyes verb, rules.yaml four_eyes.verbs)
#   account.unfreeze       — unfreeze an account
#   account.authorize      — grant/revoke a delegated account authorization
#   account.verifyOwnership — {owned, active} verdict for (iban, partyId) (ADR-0335 D2)
#
# The action namespace is the money-path scope from rules.yaml as-is (openbank-account-service
# normalises to `account`, no override needed in money_path_action_prefixes) — so the base
# four_eyes rule already flags account.freeze (verb "freeze" is in rules.yaml four_eyes.verbs)
# without any extra logic here. Do NOT add four-eyes logic in this file — that is rest.rego's
# job, surfaced to the handler via AuthzDecision.attributes.
#
# Base rest.rego already grants: operator-read-any / compliance-read-any for *.read + *.list
# (covers admin-ui / ops-console reads), so account.read/account.list ride on that unchanged.

package openbank.rest

import rego.v1

# Human operator/admin writes: the full account lifecycle (open, update pockets/goal, close,
# freeze, unfreeze, grant/revoke a delegated authorization) is an operator-console action —
# money-path mutations on this service are never party-self-service (customer opens/edits
# accounts only through customer-edge's own `customer.accounts.*` actions and its own OPA
# input, a SEPARATE principal/action namespace — this rule does not touch that surface).
allowed_reasons contains "operator-account-write" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	startswith(input.action, "account.")

	# Protected accounts (o.s.ř. §304c) have their own legal-operations duty split below; a
	# generic operator must not designate funds out of enforcement.
	not startswith(input.action, "account.protected.")
}

# Czech protected account (o.s.ř. §304c–§304e). Opening one creates an account outside general
# enforcement, so it is maker-checker across the ADR-0397 legal roles: intake/counsel records the
# court notice, a legal officer proposes the opening (account.protected.propose), a legal approver
# approves or rejects it (account.protected.establish); the service additionally refuses any
# identity holding two of those duties. Human-only:
# no machine has a reason here, and the veto below keeps the matrix path shut too.
# Not in rules.yaml role_action_matrix on purpose — a matrix line is a machine grant no policy vetoes.
#
# Front-line staff (ROLE_OPERATOR, ROLE_SUPERVISOR) serve the debtor who ASKED for the account:
# they read the request, file it on the client's behalf and record the client's withdrawal.
# Recording the court notice (the evidence that unlocks the duty) and every DECISION (propose,
# approve/reject, withdrawal confirm/decline) stay with the legal roles; four-eyes is unchanged. These are
# explicit grants: account.protected.* is excluded from operator-read-any and operator writes.
protected_account_grants := {
	"account.protected.request": {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_OPERATOR", "ROLE_SUPERVISOR"},
	"account.protected.read": {
		"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL",
		"ROLE_COMPLIANCE", "ROLE_AUDITOR", "ROLE_OPERATOR", "ROLE_SUPERVISOR",
	},
	# The notice can unlock an enforcement exception, so it is recorded by intake or counsel,
	# never by the officer who proposes nor by front-line staff (the service also refuses
	# recorder == maker/checker).
	"account.protected.notice": {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_COUNSEL"},
	"account.protected.propose": {"ROLE_LEGAL_OFFICER"},
	# approve AND reject: both are the checker's decision on a proposal.
	"account.protected.establish": {"ROLE_LEGAL_APPROVER"},
	# the debtor's signed withdrawal is recorded by intake or an officer, and confirmed or
	# declined by an approver — a second identity (the service refuses the same person).
	"account.protected.withdraw": {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_OPERATOR", "ROLE_SUPERVISOR"},
	"account.protected.withdrawDecide": {"ROLE_LEGAL_APPROVER"},
	# Protection status of an account / party (the "Chráněný účet" badge): front-line operators
	# and supervisors, the four legal roles, compliance and audit. Deliberately NOT `*.read` —
	# base rest.rego's operator-read-any grants every `*.read` to ROLE_ADMIN as well, and
	# ADR-0397 D5 keeps admin and viewer out. Status only: no debtor name, no court notice.
	"account.protected.status": {
		"ROLE_OPERATOR", "ROLE_SUPERVISOR",
		"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL",
		"ROLE_COMPLIANCE", "ROLE_AUDITOR",
	},
	# The same status by party (Customer 360). A separate action so the two machine grants below
	# (customer-edge, party-service) reach this read and nothing else.
	"account.protected.partyStatus": {
		"ROLE_OPERATOR", "ROLE_SUPERVISOR",
		"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL",
		"ROLE_COMPLIANCE", "ROLE_AUDITOR",
	},
	# Front-line hand-over of a client-supplied document: stored UNVERIFIED, changes nothing on
	# the request. Recording the court's notice itself stays account.protected.notice above.
	"account.protected.client-document": {
		"ROLE_OPERATOR", "ROLE_SUPERVISOR", "ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER",
	},
	# GDPR erasure of a client document's content; the row stays as a tombstone. Compliance or
	# counsel only — never the front-line that supplied it, and machines are vetoed below.
	"account.protected.client-document-erase": {"ROLE_COMPLIANCE", "ROLE_LEGAL_COUNSEL"},
	# The list those two pick from: ids, kinds and times only. Deliberately NOT `*.list`/`*.read`,
	# which operator-read-any would widen to ROLE_OPERATOR and ROLE_ADMIN.
	"account.protected.client-document-inventory": {"ROLE_COMPLIANCE", "ROLE_LEGAL_COUNSEL"},
	# The paged work list is for legal, compliance and audit staff. Front-line detail access
	# stays request-ID based and does not disclose which debtors are in enforcement.
	# Deliberately NOT named `*.list`/`*.read`: rest.rego's operator-read-any grants every such
	# action to ROLE_OPERATOR/ROLE_ADMIN, and which debtors are in enforcement is itself
	# sensitive (the same tipping-off reasoning as rules.yaml's kyb.monitoring.queue.list).
	"account.protected.queue": {
		"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL",
		"ROLE_COMPLIANCE", "ROLE_AUDITOR",
	},
	# §304c(4) re-designation of the enforced account: a legal officer records the bank's call on
	# the debtor, intake or an officer records the debtor's signed designation, and an approver
	# confirms or rejects it — the service refuses a confirmer who called or recorded.
	"account.protected.redesignationRequest": {"ROLE_LEGAL_OFFICER"},
	"account.protected.redesignate": {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER"},
	"account.protected.redesignationDecide": {"ROLE_LEGAL_APPROVER"},
}

allowed_reasons contains "legal-protected-account" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in protected_account_grants[input.action]
	role in input.principal.roles
}

prohibited if {
	principal_is_machine
	startswith(input.action, "account.protected.")
	not edge_party_protection_status
	not party_merge_protection_status
}

# Machine exception 1 of 2: customer-edge's own client reads a party's protection status to show
# a customer their own protected account. Caller: CustomerProtectedAccountResource, which takes the
# party only from the customer's token; contract: pacts/openbank-customer-edge-openbank-account-service.json.
# Identity-pinned via machine_named; the per-account read, the request surface and every other
# machine stay vetoed.
edge_party_protection_status if {
	machine_named("service-account-openbank-edge")
	input.action == "account.protected.partyStatus"
}

allowed_reasons contains "service-edge-protected-party-status" if {
	input.principal.type == "HUMAN"
	edge_party_protection_status
}

# Machine exception 2 of 2: party-service's own client reads the same status before it retires a
# party, and refuses the merge while a request is in progress (#19284). Caller: PartyProtectionClient;
# contract: pacts/openbank-party-service-openbank-account-service.json. Same narrow reach as above.
party_merge_protection_status if {
	machine_named("service-account-openbank-party")
	input.action == "account.protected.partyStatus"
}

allowed_reasons contains "service-party-protected-party-status" if {
	input.principal.type == "HUMAN"
	party_merge_protection_status
}

# Erasure is not part of an elevation (ADR-0406): it belongs to compliance and counsel in their own
# role. Any elevation attribute on the request, whatever its access or state, ends in a deny.
prohibited if {
	admin_elevated
	input.action == "account.protected.client-document-erase"
}

# M2M callers (verified in-repo, ADR-0034 Phase 5 caller audit).
#
# IMPORTANT (issue #266 / #395 fleet audit, PR #403): AuthorizeInterceptor.principalType()
# NEVER emits "SERVICE" — it only ever produces ANONYMOUS/AI_AGENT/HUMAN. An M2M caller
# authenticates with a Keycloak client_credentials JWT, which the interceptor classifies as
# HUMAN, and no realm client is ever granted ROLE_SERVICE. A rule gated on
# `principal.type == "SERVICE"` is therefore structurally unreachable dead code — it would
# silently deny every M2M caller below the moment AUTHZ_ENFORCE flips to true. Identify each
# caller by its Keycloak client_credentials identity instead: AuthorizeInterceptor sets
# principal.id from the JWT's preferred_username, which for a service-account token is
# deterministically "service-account-<clientId>". A role-only check (HUMAN + ROLE_OPERATOR)
# is NOT a safe substitute — real operator/admin staff also carry ROLE_OPERATOR, so that would
# over-grant account.create/account.update to any staff session, not just the M2M caller.
#
#   - customer-edge (UpstreamClient, client-id "openbank-edge" ->
#     principal.id "service-account-openbank-edge"): account.create (the onboarding
#     open-account flow, CustomerEdgeResource.openAccount) and account.update (pocket
#     add/close, savings-goal set/clear — customer self-service forwarded through the edge's
#     own M2M token with X-Customer-Party-Id for ownership, ADR-0104/ADR-0153).
#   - balance-service, statement-service, billing-service, domestic-payment, agent-service all
#     share ONE Keycloak client, client-id "openbank-services" ->
#     principal.id "service-account-openbank-services": account.read only (none declares or
#     calls a mutating account-service endpoint). Because they share a single client, OPA
#     (and any audit trail derived from it) CANNOT distinguish which of these five services
#     made a given account.read call — see Residual risk in the PR description; this is a
#     pre-existing fleet realm-client design point (ADR-0065-adjacent), not introduced here.
#
# Deliberately narrow: account.close, account.freeze, account.unfreeze, account.authorize,
# account.list and account.search have NO in-repo M2M caller today — no client code anywhere in
# the monorepo declares a call to /close, /freeze, /unfreeze or /authorizations. These sensitive
# lifecycle actions stay human-operator-only; a blanket M2M allow on a money-path account
# mutation is forbidden (rules.yaml / ADR-0034). Add a caller here only with matching evidence
# (a real @RegisterRestClient / client method + call site), not speculatively.
allowed_reasons contains "service-edge-account-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"account.create",
		"account.update",
	}
}

allowed_reasons contains "service-backend-account-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action == "account.read"
}

# 2026-08-05 (#3734): operator-account-write was role-only and rules.yaml's role_action_matrix
# grants EVERY account.* action (all ten) to ROLE_OPERATOR — which service-account-openbank-edge
# carries — so both the role-only path and matrix-allows admitted the customer-facing proxy to the
# sensitive lifecycle (close/freeze/unfreeze/authorize) and to four-eyes approval decisions. The
# exclusion above closes the role-only path; this veto closes the matrix path (base rest.rego gates
# its allow head on `not prohibited`). account.{create,update} are deliberately absent — the edge's
# verified customer self-service (onboarding open-account, pocket add/close, savings goal) rides
# service-edge-account-m2m. Reads ({read,list,search}) are out of scope here — the M2M read
# over-grant is tracked fleet-wide in #3734.
prohibited if {
	machine_named("service-account-openbank-edge")
	input.action in {
		"account.close",
		"account.freeze",
		"account.unfreeze",
		"account.authorize",
		"account.approval.decide",
	}
}

# #10486 batch 5 — per-service machine identities for the account READS that used to ride the
# shared openbank-services principal's ROLE_OPERATOR (base operator-read-any). Each caller now
# mints its bearer from its OWN Keycloak client, whose service account holds realm role ROLE_API
# only; AccountResource's RBAC already admits ROLE_API on these reads, so the rule for a principal
# is its WHOLE grant here: the reads its live code path invokes and nothing else. Every other
# ROLE_API holder is denied (account_rest_ext_test.rego: test_other_role_api_sa_denied_account_reads).
#   analytics-sink   AccountRegistryClient    GET /accounts/active               account.list
#   billing-service  AccountRestClient        GET /accounts/active, /accounts/{id} account.list, account.read
#   interest-service AccountServiceClient     GET /accounts/active, /{id}/balance  account.list, account.read
#   document-service AccountClient            GET /accounts?partyId=             account.list
#   lending-service  AccountServiceRestClient GET /accounts?partyId=             account.list
#   party-service    AccountServiceRestClient GET /accounts?partyId= (GDPR Art. 15) account.list
#                    (its protected-account status read has its own grant above)
#   psd2-service     AccountServiceRestClient GET /accounts/iban/{iban}, /{id}, /{id}/balance account.read
#                    (AIS, #15016; psd2 discloses only what the consent names)
# account.list is not narrowable by query parameter at this layer (`/accounts/active` is the whole
# active book), so each grant is a real PII read and each identity is named individually.
allowed_reasons contains "service-analytics-sink-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-analytics-sink")
	input.action == "account.list"
}

allowed_reasons contains "service-billing-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-billing")
	input.action in {"account.list", "account.read"}
}

allowed_reasons contains "service-interest-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-interest")
	input.action in {"account.list", "account.read"}
}

allowed_reasons contains "service-document-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-document")
	input.action == "account.list"
}

allowed_reasons contains "service-psd2-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-psd2")
	input.action == "account.read"
}

allowed_reasons contains "service-lending-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-lending")
	input.action == "account.list"
}

allowed_reasons contains "service-party-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-party")
	input.action == "account.list"
}

# #8481 / ADR-0341 — interest-service's own machine identity (client `openbank-interest`, ROLE_API
# plus the narrow `catalog:read` scope that product-catalog maps to CATALOG_SCOPE_READ) reads the
# published catalog: the event stream, a revision by its immutable id, and the offering it belongs
# to (CatalogInterestProfileSynchronizer). Every one of those is action catalog.read - nothing
# here reaches catalog.author, catalog.publish or the approval decisions. The shared
# openbank-services principal gets no catalog grant; the scope alone is insufficient for OPA.
allowed_reasons contains "service-interest-catalog-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-interest")
	"CATALOG_SCOPE_READ" in input.principal.roles
	input.action == "catalog.read"
}

# ADR-0340 B — tax-reporting-service's own machine identity (client `openbank-tax-reporting`,
# ROLE_API only) walks the fleet-wide ACTIVE roster for the CRS/FATCA assembly
# (CrsFatcaReportingSources.activeAccounts -> GET /accounts/active). account.list only: balances
# come from balance-service's own statement route, so this grant never reaches a balance or a
# single-account read.
allowed_reasons contains "service-tax-reporting-account-read" if {
	input.principal.type == "HUMAN"

	# Absent marker retains the legacy ABI; explicit null is not a verified marker.
	not input.principal.service_account == null
	machine_named("service-account-openbank-tax-reporting")
	input.action == "account.list"
}

allowed_reasons contains "service-gsft-deposit-roster" if {
	input.principal.type == "HUMAN"
	not input.principal.service_account == null
	machine_named("service-account-openbank-tax-reporting")
	input.action == "account.gsft.roster"
}

# ADR-0335 D2 — declared callers of the ownership projection. pension-service's own client (`openbank-pension`, ROLE_API only) verifies that a
# payout/own-account IBAN belongs to the participant and is active. It gets the ownership
# projection (AccountOwnershipResource: the answer is exactly {owned, active}, identical for an
# unknown IBAN and another party's) and NOTHING else — account.read stays denied, so a stolen
# pension credential cannot read an account, a balance or a holder. A future caller with the same
# need is added to this set with its own evidence, never by granting it account.read.
allowed_reasons contains "service-account-verify-ownership" if {
	input.principal.type == "HUMAN"
	some caller in {
		"service-account-openbank-pension", # payout / own-account checks (#12385)
		"service-account-openbank-sdd", # debtor-party check for a scoped mandate initiator (#12387)
	}
	machine_named(caller)
	input.action == "account.verifyOwnership"
}

# ADR-0380 B2: Transaction pins account-owned immutable booking context before persistence.
allowed_reasons contains "service-transaction-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-transaction")
	input.action == "account.read"
}

# #15724: Swift asks whether the ordering customer's account may be debited before it releases an MT103.
allowed_reasons contains "service-swift-account-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-swift")
	input.action == "account.read"
}

# ADR-0374 D5: only the payment rails reserve, confirm and release an account's payment limit, each
# under its own client. The veto also closes the operator and matrix paths, staff included: a person
# who could release a reservation could give a customer a second daily limit.
payment_limit_actions := {"account.paymentLimit.reserve", "account.paymentLimit.finalize"}

payment_limit_rail if {
	some caller in {
		"service-account-openbank-domestic-payment",
		"service-account-openbank-sepa-payment",
		"service-account-openbank-sepa-instant",
	}
	machine_named(caller)
}

allowed_reasons contains "service-rail-payment-limit" if {
	input.principal.type == "HUMAN"
	payment_limit_rail
	input.action in payment_limit_actions
}

prohibited if {
	input.action in payment_limit_actions
	not payment_limit_rail
}
