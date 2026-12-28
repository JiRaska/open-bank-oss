# SPDX-License-Identifier: Apache-2.0
# kyb-service REST extension (ADR-0284, ADR-0034 Phase 5).
# Extends openbank.rest with business-onboarding allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (KybResource):
#   kyb.lookup                 — POST /kyb/lookup (public-register read, creates nothing)
#   kyb.ubo.read               — GET  /kyb/ubo (beneficial-ownership register read, staff only)
#   kyb.case.start             — POST /kyb/cases (mints the entity party in party-service)
#   kyb.case.list              — GET /kyb/cases (customer: own cases; operator: review queue)
#   kyb.case.read              — GET /kyb/cases/{id}
#   kyb.case.match-initiator   — POST /kyb/cases/{id}/initiator
#   kyb.case.invite            — POST /kyb/cases/{id}/cosigners
#   kyb.invitation.claim       — POST /kyb/invitations/{token}/claim
#   kyb.case.questionnaire     — PUT  /kyb/cases/{id}/questionnaire, GET …/questionnaire/prefill
#   kyb.case.declarations      — PUT  /kyb/cases/{id}/declarations
#   kyb.case.agreement         — POST /kyb/cases/{id}/agreement, POST …/agreement/accept
#   kyb.case.sign              — POST /kyb/cases/{id}/sign
#   kyb.case.abandon           — POST /kyb/cases/{id}/abandon
#   kyb.case.review.resolve    — POST /kyb/cases/{id}/review/resolve (staff)
#   kyb.case.reject            — POST /kyb/cases/{id}/reject (staff)
#
# kyb.ubo.read is covered by the staff `kyb.` prefix rule below and is deliberately ABSENT from the
# edge list: a beneficial-ownership extract is personal data about third parties who are not the
# caller, so it belongs to the analyst working the review queue and not to a customer's own app.
#
# Same narrowing as delegation_rest_ext.rego: the customer path is granted to the EDGE principal
# only (it authenticates the human and stamps X-Customer-Party-Id, the header every customer
# handler here is scoped by), and the staff write rule EXCLUDES service-accounts outright so no
# backend service can resolve a review or reject a case by holding ROLE_OPERATOR.
#
# Do NOT gate on input.principal.type == "SERVICE": AuthorizeInterceptor never emits it
# (rules.yaml: authz_policy, issue #266).

package openbank.rest

import rego.v1

# Real staff working the review queue.
allowed_reasons contains "operator-kyb-review" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_KYC"}
	role in input.principal.roles
	startswith(input.action, "kyb.")
	not startswith(input.action, "kyb.statutory-representation.")
    input.action != "kyb.factoring-identity.read"
	# Ongoing-monitoring decisions and the four-eyes exit are the KYC reviewer's alone
	# (rules.yaml matrix, #16028); the staff prefix must not reach them.
	not startswith(input.action, "kyb.monitoring.")
}

# The customer edge proxying the customer's own business onboarding (ADR-0284 D6). Enumerated,
# not a `kyb.` prefix: review.resolve and reject are bank acts and must not be reachable on the
# edge principal, which has no route for them.
allowed_reasons contains "edge-service-kyb" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"kyb.lookup",
		"kyb.case.start",
		"kyb.case.list",
		"kyb.case.read",
		"kyb.case.match-initiator",
		"kyb.case.invite",
		"kyb.invitation.claim",
		"kyb.case.questionnaire",
		"kyb.case.declarations",
		"kyb.case.agreement",
		"kyb.case.sign",
		"kyb.case.abandon",
	}
}

allowed_reasons contains "kyb-staff-publishes-statutory-representation" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_ADMIN", "ROLE_KYC"}
    role in input.principal.roles
    input.action == "kyb.statutory-representation.publish"
}

allowed_reasons contains "delegation-inspects-statutory-attestation" if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-delegation")
    input.action == "kyb.statutory-representation.inspect"
}

# This action ends in .read. Withhold it from the generic operator and compliance
# grants in this service's bundle, as well as from the KYB staff prefix above.
operator_read_any_excluded(action) if {
    action == "kyb.factoring-identity.read"
}

allowed_reasons contains "factoring-inspects-entity-registration" if {
    input.action == "kyb.factoring-identity.read"
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    "ROLE_API" in input.principal.roles
    machine_named("service-account-openbank-factoring")
}
