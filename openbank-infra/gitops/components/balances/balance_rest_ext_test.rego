# SPDX-License-Identifier: Apache-2.0
# Unit tests for balance_rest_ext.rego (#3734 — edge/M2M write tightening).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego, and `opa test <dir>`
# would try to load it as data and die with a merge error):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/balances/balance_rest_ext.rego \
#            openbank-infra/gitops/components/balances/balance_rest_ext_test.rego
#
# Do NOT add another service's *_rest_ext.rego to the same invocation: they all extend the
# same package and would cross-contaminate allowed_reasons (issue #1797 follow-up 2).
#
# Like interest_rest_ext_test.rego, the core cases assert the FINAL decision: the matrix mock
# deliberately grants ROLE_OPERATOR the balance writes, so for the edge principal a reason
# (matrix-allows) still FIRES — only the prohibition at the allow head vetoes it. Asserting
# count(allowed_reasons) == 0 would test the wrong layer.

package openbank.rest_test

import data.openbank.rest

# The mock GRANTS the balance writes to ROLE_OPERATOR on purpose: the prohibition must beat a
# live matrix grant, or it is decoration. Reads stay granted too (edge serves customer balance
# views — three GET call sites in CustomerEdgeResource.kt).
rules_mock := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"balance.read",
		"balance.hold",
		"balance.holdRelease",
		"balance.credit",
		"balance.debit",
		"balance.initialize",
		"balance.reconciliation.run",
		"balance.approval.decide",
	]}}},
	"money_path_services": [],
	"money_path_action_prefixes": {},
	"four_eyes": {"verbs": [], "actions": []},
	"feature_flags": {"prohibited_flag_combinations": [], "money_path_flags": []},
	"shared_m2m_write_prohibition": {"reasons": []},
}

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

supervisor := {"service_account": false, "type": "HUMAN", "id": "u-sup", "roles": ["ROLE_SUPERVISOR"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

services_m2m := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

# --- the regressions this file exists to prevent ---

test_edge_may_not_credit_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.credit"}
		with data.rules as rules_mock
}

test_edge_may_not_debit_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.debit"}
		with data.rules as rules_mock
}

test_edge_may_not_hold_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.hold"}
		with data.rules as rules_mock
}

test_edge_may_not_initialize_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.initialize"}
		with data.rules as rules_mock
}

test_edge_may_not_run_reconciliation_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.reconciliation.run"}
		with data.rules as rules_mock
}

# Regression for the money-path authz gap found by PR #5686's OPA verification: real OPA
# evaluation (not just the CI unit tests) showed balance.approval.decide resolving allow=false
# for a real OPERATOR because the action was missing from rules.yaml's role_action_matrix — the
# four-eyes checker endpoint (ApprovalResource.decide) 403'd for every operator in an
# AUTHZ_ENFORCE=true environment. Fixed by adding the matrix grant; this asserts the fix AND
# that it does not reopen the edge-escalation gap the rest of this file exists to prevent.
test_edge_may_not_decide_approval_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "balance.approval.decide"}
		with data.rules as rules_mock
}

test_prohibition_fires_for_edge_on_approval_decide if {
	rest.prohibited with input as {"principal": edge, "action": "balance.approval.decide"}
		with data.rules as rules_mock
}

test_prohibition_fires_for_edge_on_write if {
	rest.prohibited with input as {"principal": edge, "action": "balance.credit"}
		with data.rules as rules_mock
}

# The prohibition must NOT catch the shared client: it is a legitimate writer with its own
# identity-scoped rule — that is exactly why this veto is edge-scoped and not interest's
# all-service-accounts shape (#3734).
test_shared_m2m_may_credit_via_identity_rule if {
	decision := rest.allow with input as {"principal": services_m2m, "action": "balance.credit"}
		with data.rules as rules_mock
	decision.allow == true
	"service-balance-m2m" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.credit"}
		with data.rules as rules_mock
}

test_shared_m2m_no_longer_admitted_via_role_only_reason if {
	# The ext reason no longer fires for a service-account principal. (The shared client can
	# still be admitted on matrix-granted actions via base matrix-allows — a pre-existing
	# rules.yaml grant this PR does not touch; its write path is the identity-scoped rule
	# asserted above.)
	not "operator-balance-write" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.credit"}
		with data.rules as rules_mock
}

# --- what must keep working ---

test_operator_may_credit if {
	decision := rest.allow with input as {"principal": operator, "action": "balance.credit"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-balance-write" in rest.allowed_reasons with input as {"principal": operator, "action": "balance.credit"}
		with data.rules as rules_mock
}

test_operator_may_decide_approval if {
	decision := rest.allow with input as {"principal": operator, "action": "balance.approval.decide"}
		with data.rules as rules_mock
	decision.allow == true
	decision.reason == "matrix-allows"
}

test_supervisor_may_set_overdraft_limit if {
	decision := rest.allow with input as {"principal": supervisor, "action": "balance.overdraftLimit"}
		with data.rules as rules_mock
	decision.allow == true
}

test_edge_may_read if {
	decision := rest.allow with input as {"principal": edge, "action": "balance.read"}
		with data.rules as rules_mock
	decision.allow == true
}

test_edge_may_manage_own_balance_alert if {
	read := rest.allow with input as {"principal": edge, "action": "balance.alert.read"}
		with data.rules as rules_mock
	update := rest.allow with input as {"principal": edge, "action": "balance.alert.update"}
		with data.rules as rules_mock
	read.allow == true
	update.allow == true
}

test_other_service_may_not_change_balance_alert if {
	rest.allow == false with input as {"principal": services_m2m, "action": "balance.alert.update"}
		with data.rules as rules_mock
}

# Known-positive that the base policy and the extension are both loaded: a negative suite would
# pass vacuously without them. operator-balance-write is the EXTENSION's reason, so its presence
# proves the ext; matrix-allows proving the base+data wiring comes from test_edge_may_read above
# (the edge holds no balance grant outside the matrix mock).
test_extension_is_loaded if {
	"operator-balance-write" in rest.allowed_reasons with input as {"principal": operator, "action": "balance.hold"}
		with data.rules as rules_mock
}

# --- #10486 batch 2: transaction-service and settlement-service own identities (ROLE_API only) ---

transaction_m2m := {"service_account": true, "client_id": "openbank-transaction", "type": "HUMAN", "id": "service-account-openbank-transaction", "roles": ["ROLE_API"]}

settlement_m2m := {"service_account": true, "client_id": "openbank-settlement", "type": "HUMAN", "id": "service-account-openbank-settlement", "roles": ["ROLE_API"]}

other_role_api_sa := {"service_account": true, "client_id": "openbank-mcp-service", "type": "HUMAN", "id": "service-account-openbank-mcp-service", "roles": ["ROLE_API"]}

balance_actions := {
	"balance.read", "balance.hold", "balance.holdRelease", "balance.credit", "balance.debit",
	"balance.initialize", "balance.reconciliation.read", "balance.reconciliation.run",
	"balance.overdraftLimit", "balance.approval.decide",
}

test_transaction_may_hold_and_release_via_its_identity_rule if {
	every action in {"balance.hold", "balance.holdRelease"} {
		decision := rest.allow with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
		decision.allow == true
		"service-transaction-balance-hold" in rest.allowed_reasons with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_settlement_may_debit_and_credit_via_its_identity_rule if {
	every action in {"balance.debit", "balance.credit"} {
		decision := rest.allow with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
		decision.allow == true
		"service-settlement-balance-move" in rest.allowed_reasons with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# The ledger-projection workflow reserves cover through the same named m2m client.
# Only journal projection may consume it; no direct release grant accompanies this hold.
test_settlement_may_reserve_projection_cover if {
	decision := rest.allow with input as {"principal": settlement_m2m, "action": "balance.hold"}
		with data.rules as rules_mock
	decision.allow == true
	"service-settlement-balance-cover" in rest.allowed_reasons with input as {"principal": settlement_m2m, "action": "balance.hold"}
		with data.rules as rules_mock
}

test_batch2_identities_denied_every_other_balance_action if {
	every action in balance_actions - {"balance.hold", "balance.holdRelease"} {
		rest.allow == false with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
	}
	every action in balance_actions - {"balance.debit", "balance.credit", "balance.hold"} {
		rest.allow == false with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# BalanceResource admits ROLE_API on every write: OPA is the only control for any other ROLE_API
# holder. Remove a principal.id line above and this goes red.
test_other_role_api_sa_may_not_write if {
	every action in {"balance.hold", "balance.holdRelease", "balance.debit", "balance.credit"} {
		rest.allow == false with input as {"principal": other_role_api_sa, "action": action}
			with data.rules as rules_mock
	}
}

test_batch2_balance_rules_do_not_admit_the_shared_client if {
	not "service-transaction-balance-hold" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.hold"}
		with data.rules as rules_mock
	not "service-settlement-balance-move" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.debit"}
		with data.rules as rules_mock
}

test_settlement_cover_rejects_wrong_principal_type if {
	rest.allow == false with input as {
		"principal": {"service_account": true, "client_id": "openbank-settlement", "type": "AGENT", "id": "service-account-openbank-settlement", "roles": ["ROLE_API"]},
		"action": "balance.hold",
	}
		with data.rules as rules_mock
}

# --- ADR-0340 B: tax-reporting's own identity may read balances, nothing else ---

tax_reporting_m2m := {"service_account": true, "client_id": "openbank-tax-reporting", "type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]}

test_tax_reporting_may_read_balance_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": tax_reporting_m2m, "action": "balance.read"}
		with data.rules as rules_mock
	decision.allow == true
	"service-tax-reporting-balance-read" in rest.allowed_reasons with input as {"principal": tax_reporting_m2m, "action": "balance.read"}
		with data.rules as rules_mock
}

test_tax_reporting_denied_every_other_balance_action if {
	every action in balance_actions - {"balance.read"} {
		rest.allow == false with input as {"principal": tax_reporting_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_tax_reporting_balance_rule_does_not_admit_other_service_accounts if {
	not "service-tax-reporting-balance-read" in rest.allowed_reasons with input as {"principal": other_role_api_sa, "action": "balance.read"}
		with data.rules as rules_mock
	not "service-tax-reporting-balance-read" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.read"}
		with data.rules as rules_mock
}

# Current PEP marker must be explicit true with the matching client. Absent is the
# deliberate legacy ABI; explicit null is malformed and must not borrow that path.
tax_reporting_guard_identity := {"type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]}

test_tax_reporting_current_and_absent_legacy_allowed if {
	every principal in [tax_reporting_guard_identity, object.union(tax_reporting_guard_identity, {"service_account": true, "client_id": "openbank-tax-reporting"})] {
		rest.allow.allow with input as {"principal": principal, "action": "balance.read"}
	}
}

test_tax_reporting_explicit_null_marker_denied if {
	not rest.allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, {"service_account": null, "client_id": "openbank-tax-reporting"}), "action": "balance.read"}
}

test_tax_reporting_false_or_bad_client_binding_denied if {
	every changed in [
		{"service_account": false, "client_id": "openbank-tax-reporting"},
		{"service_account": true, "client_id": "another-client"},
		{"service_account": true},
		{"service_account": true, "client_id": "openbank-tax-reporting", "id": "service-account-another-client"},
	] {
		not rest.allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, changed), "action": "balance.read"}
	}
}

# --- #17802: the diagnostic posting read is the statement check's grant, plus staff ---

statement_m2m := {"service_account": true, "client_id": "openbank-statement", "type": "HUMAN", "id": "service-account-openbank-statement", "roles": ["ROLE_API"]}

# The mock matrix grants the new action to ROLE_OPERATOR, so the edge veto is tested against a
# live grant, not against an absence.
movements_mock := object.union(rules_mock, {"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["balance.movements.read"]}}}})

test_statement_check_may_read_movements if {
	rest.allow.allow with input as {"principal": statement_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock
}

test_operator_may_read_movements if {
	rest.allow.allow with input as {"principal": operator, "action": "balance.movements.read"}
		with data.rules as movements_mock
}

test_other_role_api_service_account_denied_movements if {
	not rest.allow.allow with input as {"principal": other_role_api_sa, "action": "balance.movements.read"}
		with data.rules as movements_mock
	not rest.allow.allow with input as {"principal": tax_reporting_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock
}

test_customer_edge_and_shared_client_denied_movements_despite_matrix if {
	not rest.allow.allow with input as {"principal": edge, "action": "balance.movements.read"}
		with data.rules as movements_mock
	not rest.allow.allow with input as {"principal": services_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock
}

test_statement_identity_gets_nothing_else if {
	every action in balance_actions {
		not rest.allow.allow with input as {"principal": statement_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# The edge identity carries ROLE_OPERATOR: prove the operator ALLOW reason does not fire for it at
# all (principal_is_machine), and that the shared client gets no movements reason either.
test_operator_movements_reason_never_fires_for_machines if {
	not "operator-balance-movements-read" in rest.allowed_reasons with input as {"principal": edge, "action": "balance.movements.read"}
		with data.rules as movements_mock
	not "operator-balance-movements-read" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock
	not "service-statement-posting-check" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock

	# Final decision, not only the reason: the matrix mock still grants ROLE_OPERATOR, so only the
	# machine prohibition at the allow head stands between these identities and the read.
	not rest.allow.allow with input as {"principal": edge, "action": "balance.movements.read"}
		with data.rules as movements_mock
	not rest.allow.allow with input as {"principal": services_m2m, "action": "balance.movements.read"}
		with data.rules as movements_mock
}

# --- interest-service's own identity reads balances through account-service, nothing else ---
# account-service propagates the caller's bearer to balance-service (BalanceAuthPropagationFilter),
# so the principal that reaches this policy for GET /accounts/{id}/balance is interest's own.

interest_m2m := {"service_account": true, "client_id": "openbank-interest", "type": "HUMAN", "id": "service-account-openbank-interest", "roles": ["ROLE_API"]}

test_interest_may_read_balance_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": interest_m2m, "action": "balance.read"}
		with data.rules as rules_mock
	decision.allow == true
	"service-interest-balance-read" in rest.allowed_reasons with input as {"principal": interest_m2m, "action": "balance.read"}
		with data.rules as rules_mock
}

test_interest_denied_every_other_balance_action if {
	every action in balance_actions - {"balance.read"} {
		rest.allow == false with input as {"principal": interest_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_interest_balance_rule_does_not_admit_other_service_accounts if {
	not "service-interest-balance-read" in rest.allowed_reasons with input as {"principal": other_role_api_sa, "action": "balance.read"}
		with data.rules as rules_mock
	not "service-interest-balance-read" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "balance.read"}
		with data.rules as rules_mock
}

test_interest_renamed_client_cannot_borrow_the_rule if {
	not rest.allow.allow with input as {"principal": object.union(interest_m2m, {"client_id": "another-client"}), "action": "balance.read"}
		with data.rules as rules_mock
}

# --- ADR-0397/0399: human-only maker/checker release, with step-up still in shadow ---

legal_rules_mock := object.union(rules_mock, {
	"authz": {"role_action_matrix": {
		"ROLE_LEGAL_SUPERVISOR": {"grant": ["balance.legal.release.request"]},
		"ROLE_LEGAL_APPROVER": {"grant": ["balance.legal.release.approve"]},
	}},
	"step_up": {
		"enforce": false,
		"max_age_seconds": 300,
		"acr": "passkey-stepup",
		"actions": ["balance.legal.release.request", "balance.legal.release.approve"],
	},
})

legal_supervisor := {"service_account": false, "type": "HUMAN", "id": "u-lsup", "roles": ["ROLE_LEGAL_SUPERVISOR"]}

legal_approver := {"service_account": false, "type": "HUMAN", "id": "u-lapp", "roles": ["ROLE_LEGAL_APPROVER"]}

legal_machine := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_LEGAL_SUPERVISOR", "ROLE_LEGAL_APPROVER", "ROLE_API"]}

legal_api_human := {"service_account": false, "type": "HUMAN", "id": "u-api", "roles": ["ROLE_API"]}

test_legal_supervisor_may_only_request_release_in_shadow_step_up if {
	request := rest.allow with input as {"principal": legal_supervisor, "action": "balance.legal.release.request"}
		with data.rules as legal_rules_mock
	request.allow == true
	request.attributes.step_up_shadow_violation
	not rest.allow.allow with input as {"principal": legal_supervisor, "action": "balance.legal.release.approve"}
		with data.rules as legal_rules_mock
}

test_legal_approver_may_only_approve_release_in_shadow_step_up if {
	approval := rest.allow with input as {"principal": legal_approver, "action": "balance.legal.release.approve"}
		with data.rules as legal_rules_mock
	approval.allow == true
	approval.attributes.step_up_shadow_violation
	not rest.allow.allow with input as {"principal": legal_approver, "action": "balance.legal.release.request"}
		with data.rules as legal_rules_mock
}

test_generic_supervisor_and_api_role_have_no_legal_grant if {
	every principal in [supervisor, legal_api_human] {
		every action in {
			"balance.legal.release.request",
			"balance.legal.release.approve",
			"balance.legal.apply",
			"balance.legal.authorize",
		} {
			not rest.allow.allow with input as {"principal": principal, "action": action}
				with data.rules as legal_rules_mock
		}
	}
}

test_machine_holding_legal_roles_is_explicitly_vetoed if {
	every action in {"balance.legal.release.request", "balance.legal.release.approve"} {
		rest.prohibited with input as {"principal": legal_machine, "action": action}
			with data.rules as legal_rules_mock
		not rest.allow.allow with input as {"principal": legal_machine, "action": action}
			with data.rules as legal_rules_mock
	}
}

# --- ADR-0406 slice 2: an ADMIN under a JIT elevation verified against legal-process ---------
# The service's AdminElevationAugmentor adds the record's roles and the admin_elevation_*
# attributes; rest.rego's shared vetoes (expiry, READ scope, machine) apply unchanged.
elev_rules_mock := object.union(legal_rules_mock, {"admin_elevation": {
	"elevatable_roles": ["ROLE_LEGAL_SUPERVISOR", "ROLE_LEGAL_APPROVER"],
	"read_actions": ["account.protected.read"],
	"write_actions": ["balance.legal.release.request", "balance.legal.release.approve"],
	"excluded_actions": ["legal.court-notification.unmatched.read"],
}})

elev_now := time.now_ns() / 1000000000

elevated_admin(role) := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN", role]}

elev_attrs(role, access, expires_at) := {
	"admin_elevation_id": "e-1",
	"admin_elevation_expires_at": expires_at,
	"admin_elevation_access": access,
	"admin_elevation_roles": [role],
}

elev_input(principal, action, attrs) := {"principal": principal, "action": action, "attributes": attrs}

test_plain_admin_cannot_release_legal_funds if {
	not rest.allow.allow with input as elev_input(
		{"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]},
		"balance.legal.release.request", {},
	)
		with data.rules as elev_rules_mock
}

test_live_write_elevation_requests_and_approves_release if {
	rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_SUPERVISOR"), "balance.legal.release.request",
		elev_attrs("ROLE_LEGAL_SUPERVISOR", "WRITE", elev_now + 600),
	)
		with data.rules as elev_rules_mock
	rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_APPROVER"), "balance.legal.release.approve",
		elev_attrs("ROLE_LEGAL_APPROVER", "WRITE", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

test_expired_elevation_cannot_release if {
	not rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_SUPERVISOR"), "balance.legal.release.request",
		elev_attrs("ROLE_LEGAL_SUPERVISOR", "WRITE", elev_now - 1),
	)
		with data.rules as elev_rules_mock
}

test_read_elevation_cannot_release if {
	not rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_SUPERVISOR"), "balance.legal.release.request",
		elev_attrs("ROLE_LEGAL_SUPERVISOR", "READ", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

test_machine_with_elevation_attributes_cannot_release if {
	not rest.allow.allow with input as elev_input(
		legal_machine, "balance.legal.release.request",
		elev_attrs("ROLE_LEGAL_SUPERVISOR", "WRITE", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

# A READ elevation neither removes the admin's ordinary reads nor lets any write through.
test_read_elevation_keeps_ordinary_reads_and_denies_writes if {
	person := elevated_admin("ROLE_LEGAL_SUPERVISOR")
	every action in ["balance.read", "balance.movements.read", "balance.reconciliation.read"] {
		rest.allow.allow with input as elev_input({"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}, action, {})
			with data.rules as elev_rules_mock
		every access in ["READ", "WRITE"] {
			rest.allow.allow with input as elev_input(person, action, elev_attrs("ROLE_LEGAL_SUPERVISOR", access, elev_now + 600))
				with data.rules as elev_rules_mock
		}
	}
	every action in ["balance.credit", "balance.debit", "balance.overdraftLimit", "balance.legal.release.request"] {
		not rest.allow.allow with input as elev_input(person, action, elev_attrs("ROLE_LEGAL_SUPERVISOR", "READ", elev_now + 600))
			with data.rules as elev_rules_mock
	}
}

# The queue contains the maker's instruction. A machine can carry a staff role,
# but only a human checker may inspect or decide a parked request.
test_approval_queue_is_for_staff if {
	every action in {"balance.approval.read", "balance.approval.decide"} {
		decision := rest.allow with input as {"principal": operator, "action": action} with data.rules as rules_mock
		decision.allow == true
		every caller in {services_m2m, edge} {
			rest.allow == false with input as {"principal": caller, "action": action} with data.rules as rules_mock
			rest.prohibited with input as {"principal": caller, "action": action} with data.rules as rules_mock
		}
	}
}
