# SPDX-License-Identifier: Apache-2.0
# Unit tests for lending_rest_ext.rego (2026-08-05, #3734).
#
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/lending/lending_rest_ext.rego \
#            openbank-infra/gitops/components/lending/lending_rest_ext_test.rego

package openbank.rest_test

import rego.v1

import data.openbank.rest

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

shared := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

# The matrix grants ROLE_OPERATOR eight lending writes (+ reads) — this is what matrix-allows
# re-admits to the edge without the veto. Shape mirrors
# data.rules.authz.role_action_matrix[role].grant[_] (rules-opa-data.yaml).
rules_mock := {"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
	"lending.approve",
	"lending.collateralDecide",
	"lending.collateralRegister",
	"lending.create",
	"lending.disburse",
	"lending.list",
	"lending.read",
	"lending.repay",
	"lending.reschedule",
	"lending.writeoff",
]}}}}

# --- humans: unchanged ---

test_operator_disburses if {
	rest.allow with input as {"principal": operator, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_operator_marks_default if {
	rest.allow with input as {"principal": operator, "action": "lending.default.mark"}
		with data.rules as rules_mock
}

# --- edge: verified customer loan application preserved via the identity rule ---

test_edge_may_intake_via_identity_rule if {
	rest.allow with input as {"principal": edge, "action": "lending.intake"}
		with data.rules as rules_mock
}

# --- edge: all eight matrix-granted writes closed on BOTH paths ---

test_edge_denied_approve if {
	not rest.allow with input as {"principal": edge, "action": "lending.approve"}
		with data.rules as rules_mock
}

test_edge_denied_collateral_decide if {
	not rest.allow with input as {"principal": edge, "action": "lending.collateralDecide"}
		with data.rules as rules_mock
}

test_edge_denied_collateral_register if {
	not rest.allow with input as {"principal": edge, "action": "lending.collateralRegister"}
		with data.rules as rules_mock
}

test_edge_denied_create if {
	not rest.allow with input as {"principal": edge, "action": "lending.create"}
		with data.rules as rules_mock
}

test_edge_denied_disburse if {
	not rest.allow with input as {"principal": edge, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_edge_denied_repay if {
	not rest.allow with input as {"principal": edge, "action": "lending.repay"}
		with data.rules as rules_mock
}

test_edge_denied_reschedule if {
	not rest.allow with input as {"principal": edge, "action": "lending.reschedule"}
		with data.rules as rules_mock
}

test_edge_denied_writeoff if {
	not rest.allow with input as {"principal": edge, "action": "lending.writeoff"}
		with data.rules as rules_mock
}

# ADR-0211 explicit origination commands: denied to the edge on the desk actions (the
# customer's own withdrawal rides the identity-scoped lending.intake rule instead).
test_edge_denied_origination_commands if {
	every action in ["lending.withdraw", "lending.submitDocuments", "lending.sign"] {
		not rest.allow with input as {"principal": edge, "action": action}
			with data.rules as rules_mock
	}
}

# The three desk roles reach the new origination commands, mirroring @RolesAllowed.
test_desk_roles_run_origination_commands if {
	every role in ["ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK", "ROLE_COMPLIANCE"] {
		every action in ["lending.withdraw", "lending.submitDocuments", "lending.sign"] {
			rest.allow with input as {
				"principal": {"type": "HUMAN", "id": "u-desk", "roles": [role]},
				"action": action,
			}
				with data.rules as rules_mock
		}
	}
}

# --- edge: non-matrix writes closed by the exclusion alone ---

test_edge_denied_acceleration_execute if {
	not rest.allow with input as {"principal": edge, "action": "lending.acceleration.execute"}
		with data.rules as rules_mock
}

test_edge_denied_approval_decide if {
	not rest.allow with input as {"principal": edge, "action": "lending.approval.decide"}
		with data.rules as rules_mock
}

test_edge_veto_fires_on_disburse if {
	rest.prohibited with input as {"principal": edge, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_edge_no_operator_rule_on_disburse if {
	not "operator-lending-write" in rest.allowed_reasons
		with input as {"principal": edge, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_shared_no_operator_rule_on_create if {
	not "operator-lending-write" in rest.allowed_reasons
		with input as {"principal": shared, "action": "lending.create"}
		with data.rules as rules_mock
}

# ── ADR-0269 rule 2: the credit-offer eligibility read (issue #8918) ─────────────────────────

test_shared_service_may_read_credit_offer_eligibility if {
	"service-credit-offer-eligibility" in rest.allowed_reasons
		with input as {"principal": shared, "action": "lending.creditOffer.eligibility"}
		with data.rules as rules_mock
}

# The rule opens ONE action. The shared client is every backend service at once, so a rule that
# leaked past its action would hand all of them a lending endpoint they have no business in.
test_shared_service_gets_nothing_else_from_that_rule if {
	not "service-credit-offer-eligibility" in rest.allowed_reasons
		with input as {"principal": shared, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_shared_service_gets_no_read_of_loans_from_that_rule if {
	not "service-credit-offer-eligibility" in rest.allowed_reasons
		with input as {"principal": shared, "action": "lending.read"}
		with data.rules as rules_mock
}

# And it is scoped to the identity, not to the action alone: the edge does not inherit it.
test_edge_does_not_inherit_the_eligibility_rule if {
	not "service-credit-offer-eligibility" in rest.allowed_reasons
		with input as {"principal": edge, "action": "lending.creditOffer.eligibility"}
		with data.rules as rules_mock
}

# --- ADR-0314 D4: the risk engine's loan-book read ---

risk_engine := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_API"]}

other_api_client := {"service_account": true, "client_id": "openbank-interest", "type": "HUMAN", "id": "service-account-openbank-interest", "roles": ["ROLE_API"]}

credit_risk := {"service_account": false, "type": "HUMAN", "id": "u-cr", "roles": ["ROLE_CREDIT_RISK"]}

test_risk_engine_may_read_loan_book if {
	rest.allow with input as {"principal": risk_engine, "action": "lending.book.read"}
		with data.rules as rules_mock
}

test_risk_engine_may_not_write_via_the_book_rule if {
	not rest.allow with input as {"principal": risk_engine, "action": "lending.disburse"}
		with data.rules as rules_mock
}

test_other_role_api_client_may_not_read_loan_book if {
	not rest.allow with input as {"principal": other_api_client, "action": "lending.book.read"}
		with data.rules as rules_mock
}

test_shared_service_may_read_party_arrears if {
	"service-party-arrears-read" in rest.allowed_reasons
		with input as {"principal": risk_engine, "action": "lending.arrears.read"}
		with data.rules as rules_mock
}

test_other_role_api_client_may_not_read_party_arrears if {
	not rest.allow with input as {"principal": other_api_client, "action": "lending.arrears.read"}
		with data.rules as rules_mock
}

test_party_arrears_rule_opens_nothing_else if {
	not "service-party-arrears-read" in rest.allowed_reasons
		with input as {"principal": risk_engine, "action": "lending.list"}
		with data.rules as rules_mock
}

party_service := {"service_account": true, "client_id": "openbank-party", "type": "HUMAN", "id": "service-account-openbank-party", "roles": ["ROLE_API"]}

test_party_service_may_read_open_credit if {
	rest.allow with input as {"principal": party_service, "action": "lending.openCredit.read"}
		with data.rules as rules_mock
}

test_other_clients_may_not_read_open_credit if {
	every principal in {other_api_client, risk_engine} {
		not rest.allow with input as {"principal": principal, "action": "lending.openCredit.read"}
			with data.rules as rules_mock
	}
}

test_staff_and_the_edge_may_not_read_open_credit if {
	every role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_COMPLIANCE", "ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK", "ROLE_API"} {
		staff := {"service_account": false, "type": "HUMAN", "id": "staff-1", "roles": [role]}
		not rest.allow with input as {"principal": staff, "action": "lending.openCredit.read"}
			with data.rules as rules_mock
	}
	edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}
	not rest.allow with input as {"principal": edge, "action": "lending.openCredit.read"}
		with data.rules as rules_mock
}

test_party_service_may_read_nothing_else_here if {
	every action in {"lending.arrears.read", "lending.book.read", "lending.list", "lending.disburse"} {
		not rest.allow with input as {"principal": party_service, "action": action}
			with data.rules as rules_mock
	}
}

finrep_service := {"service_account": true, "client_id": "openbank-finrep", "type": "HUMAN", "id": "service-account-openbank-finrep", "roles": ["ROLE_API"]}

test_finrep_may_read_exposure_quality if {
	"service-finrep-exposure-quality-read" in rest.allowed_reasons
		with input as {"principal": finrep_service, "action": "lending.exposureQuality.read"}
		with data.rules as rules_mock
	rest.allow with input as {"principal": finrep_service, "action": "lending.exposureQuality.read"}
		with data.rules as rules_mock
}

test_finrep_may_read_nothing_else_here if {
	every action in {"lending.book.read", "lending.arrears.read", "lending.openCredit.read", "lending.list", "lending.disburse"} {
		not rest.allow with input as {"principal": finrep_service, "action": action}
			with data.rules as rules_mock
	}
}

test_other_machines_may_not_read_exposure_quality if {
	every principal in [risk_engine, other_api_client, party_service, edge] {
		not rest.allow with input as {"principal": principal, "action": "lending.exposureQuality.read"}
			with data.rules as rules_mock
	}
}

test_shared_client_with_staff_roles_may_not_read_exposure_quality if {
	every role in {"ROLE_OPERATOR", "ROLE_COMPLIANCE", "ROLE_CREDIT_RISK", "ROLE_ADMIN"} {
		not rest.allow with input as {
			"principal": object.union(risk_engine, {"roles": ["ROLE_API", role]}),
			"action": "lending.exposureQuality.read",
		}
			with data.rules as rules_mock
	}
}

test_credit_risk_may_read_exposure_quality if {
	rest.allow with input as {"principal": credit_risk, "action": "lending.exposureQuality.read"}
		with data.rules as rules_mock
}

test_credit_risk_may_read_loan_book if {
	rest.allow with input as {"principal": credit_risk, "action": "lending.book.read"}
		with data.rules as rules_mock
}

test_edge_denied_loan_book if {
	not rest.allow with input as {"principal": edge, "action": "lending.book.read"}
		with data.rules as rules_mock
}

# ── #10746: ledger backfill — ROLE_ADMIN humans only, every service account vetoed ───────────

admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}

shared_admin := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_ADMIN", "ROLE_OPERATOR"]}

backfill_actions := [
	"lending.ledgerBackfill.read",
	"lending.ledgerBackfill.propose",
	"lending.ledgerBackfill.decide",
	"lending.ledgerBackfill.execute",
]

test_admin_may_run_every_backfill_action if {
	every action in backfill_actions {
		rest.allow with input as {"principal": admin, "action": action}
			with data.rules as rules_mock
	}
}

test_operator_denied_every_backfill_action if {
	every action in backfill_actions {
		not rest.allow with input as {"principal": operator, "action": action}
			with data.rules as rules_mock
	}
}

test_service_account_with_admin_role_denied_every_backfill_action if {
	every action in backfill_actions {
		not rest.allow with input as {"principal": shared_admin, "action": action}
			with data.rules as rules_mock
	}
}

test_edge_denied_backfill_execute if {
	not rest.allow with input as {"principal": edge, "action": "lending.ledgerBackfill.execute"}
		with data.rules as rules_mock
}

test_credit_risk_denied_backfill_decide if {
	not rest.allow with input as {
		"principal": {"service_account": false, "type": "HUMAN", "id": "u-risk", "roles": ["ROLE_CREDIT_RISK"]},
		"action": "lending.ledgerBackfill.decide",
	}
		with data.rules as rules_mock
}

# Control: the veto is scoped to the backfill; an admin's other lending writes are untouched.
test_backfill_veto_does_not_touch_other_admin_writes if {
	not rest.prohibited with input as {"principal": admin, "action": "lending.disburse"}
		with data.rules as rules_mock
}

# ── #10618: ROLE_FINANCE runs the backfill; the service-account veto still holds ───────────────

finance := {"service_account": false, "type": "HUMAN", "id": "u-fin", "roles": ["ROLE_FINANCE"]}

test_finance_may_run_every_backfill_action if {
	every action in backfill_actions {
		rest.allow with input as {"principal": finance, "action": action}
			with data.rules as rules_mock
	}
}

test_service_account_with_finance_role_denied_every_backfill_action if {
	every action in backfill_actions {
		not rest.allow with input as {
			"principal": {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_FINANCE"]},
			"action": action,
		}
			with data.rules as rules_mock
	}
}

# The finance grant is scoped to the backfill: it opens no other lending action.
test_finance_denied_other_lending_writes if {
	every action in ["lending.disburse", "lending.approve", "lending.writeoff", "lending.create"] {
		not rest.allow with input as {"principal": finance, "action": action}
			with data.rules as rules_mock
	}
}

test_treasury_roles_denied_backfill if {
	every action in backfill_actions {
		not rest.allow with input as {
			"principal": {"service_account": false, "type": "HUMAN", "id": "u-tr", "roles": ["ROLE_TREASURY_DEALER", "ROLE_TREASURY_APPROVER"]},
			"action": action,
		}
			with data.rules as rules_mock
	}
}

# --- human review of an engine decline: a person's decision, never a machine's ---

credit_risk := {"service_account": false, "type": "HUMAN", "id": "u-cr", "roles": ["ROLE_CREDIT_RISK"]}

credit_risk_machine := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_CREDIT_RISK"]}

test_credit_risk_human_decides_decline_review if {
	rest.allow with input as {"principal": credit_risk, "action": "lending.declineReview.decide"}
	rest.allow with input as {"principal": credit_risk, "action": "lending.declineReview.read"}
}

test_machine_with_credit_risk_role_denied_decline_review if {
	not rest.allow with input as {"principal": credit_risk_machine, "action": "lending.declineReview.decide"}
	not rest.allow with input as {"principal": credit_risk_machine, "action": "lending.declineReview.read"}
}

test_edge_denied_decline_review_decision if {
	not rest.allow with input as {"principal": edge, "action": "lending.declineReview.decide"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": edge, "action": "lending.declineReview.read"}
		with data.rules as rules_mock
}

test_edge_may_still_request_review_via_intake_identity if {
	rest.allow with input as {"principal": edge, "action": "lending.intake"}
}

test_czech_policy_is_scoped_to_human_credit_risk_staff if {
	actor := {"type": "HUMAN", "id": "test-credit-risk", "service_account": false, "roles": ["ROLE_CREDIT_RISK"]}
	every action in {"lending.policy.propose", "lending.policy.read", "lending.policy.decide"} {
		"credit-risk-cz-policy" in rest.allowed_reasons with input as {"principal": actor, "action": action}
		not "credit-risk-cz-policy" in rest.allowed_reasons with input as {"principal": object.union(actor, {"service_account": true}), "action": action}
	}
}
