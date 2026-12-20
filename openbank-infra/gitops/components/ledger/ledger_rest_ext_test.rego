# SPDX-License-Identifier: Apache-2.0
# Unit tests for ledger_rest_ext.rego (#3734 — edge/M2M write tightening).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego, and `opa test <dir>`
# would try to load it as data and die with a merge error):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/ledger/ledger_rest_ext.rego \
#            openbank-infra/gitops/components/ledger/ledger_rest_ext_test.rego
#
# Do NOT add another service's *_rest_ext.rego to the same invocation: they all extend the
# same package and would cross-contaminate allowed_reasons (issue #1797 follow-up 2).
#
# The core cases assert the FINAL decision: the matrix mock deliberately grants ROLE_OPERATOR
# the ledger writes, so for the edge principal a reason (matrix-allows) still FIRES — only the
# prohibition at the allow head vetoes it. Asserting count(allowed_reasons) == 0 would test
# the wrong layer.

package openbank.rest_test

import data.openbank.rest

# The mock GRANTS the matrix-covered ledger writes to ROLE_OPERATOR on purpose: the prohibition
# must beat a live matrix grant, or it is decoration. ledger.approve is deliberately ABSENT —
# the matrix does not grant it in production either, so its edge denial rides the rule
# exclusion alone (asserted separately).
rules_mock := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"ledger.create",
		"ledger.reverse",
		"ledger.trigger",
		"ledger.replay",
	]}}},
	"money_path_services": [],
	"money_path_action_prefixes": {},
	"four_eyes": {"verbs": [], "actions": []},
	"feature_flags": {"prohibited_flag_combinations": [], "money_path_flags": []},
	"shared_m2m_write_prohibition": {"reasons": []},
}

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

services_m2m := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

# --- the regressions this file exists to prevent ---

test_edge_may_not_create_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_edge_may_not_reverse_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "ledger.reverse"}
		with data.rules as rules_mock
}

test_edge_may_not_trigger_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "ledger.trigger"}
		with data.rules as rules_mock
}

test_edge_may_not_replay_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "ledger.replay"}
		with data.rules as rules_mock
}

test_edge_may_not_attest_year_close if {
	# No matrix grant for ledger.approve (mirrors production): the denial rides the
	# service-account exclusion on operator-year-close-attest — and the prohibition backstops
	# it against any future matrix edit.
	rest.allow == false with input as {"principal": edge, "action": "ledger.approve"}
		with data.rules as rules_mock
	rest.prohibited with input as {"principal": edge, "action": "ledger.approve"}
		with data.rules as rules_mock
}

test_prohibition_fires_for_edge_on_write if {
	rest.prohibited with input as {"principal": edge, "action": "ledger.create"}
		with data.rules as rules_mock
}

# The prohibition must NOT catch the shared client: transaction/lending/settlement posting is
# the whole reason the graduated identity-scoped rules exist — that is exactly why this veto
# is edge-scoped and not interest's all-service-accounts shape (#3734).
test_shared_m2m_may_post_via_identity_rule if {
	decision := rest.allow with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"service-ledger-post" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_shared_m2m_may_reverse_via_identity_rule if {
	decision := rest.allow with input as {"principal": services_m2m, "action": "ledger.reverse"}
		with data.rules as rules_mock
	decision.allow == true
	"service-ledger-reverse" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.reverse"}
		with data.rules as rules_mock
}

test_shared_m2m_may_not_create_close_draft if {
	rest.allow == false with input as {"principal": services_m2m, "action": "ledger.close.draft"}
		with data.rules as rules_mock
}

test_shared_m2m_no_longer_admitted_via_role_only_reason if {
	# The ext reason no longer fires for a service-account principal. (The shared client can
	# still be admitted on matrix-granted actions via base matrix-allows — a pre-existing
	# rules.yaml grant this PR does not touch; its write path is the identity-scoped rules
	# asserted above.)
	not "operator-ledger-write" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

# --- what must keep working ---

test_operator_may_create if {
	decision := rest.allow with input as {"principal": operator, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-ledger-write" in rest.allowed_reasons with input as {"principal": operator, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_operator_may_attest_year_close if {
	decision := rest.allow with input as {"principal": operator, "action": "ledger.approve"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-year-close-attest" in rest.allowed_reasons with input as {"principal": operator, "action": "ledger.approve"}
		with data.rules as rules_mock
}

test_operator_may_create_close_draft if {
	decision := rest.allow with input as {"principal": operator, "action": "ledger.close.draft"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-ledger-close-draft" in rest.allowed_reasons with input as {"principal": operator, "action": "ledger.close.draft"}
		with data.rules as rules_mock
}

# #12906: the four-eyes workbench is staff-only. Without these grants both actions deny
# every caller; without the prohibition base operator-read-any still admits an M2M reader.
test_operator_may_read_and_decide_journal_approvals if {
	every action in {"ledger.approval.read", "ledger.approval.decide"} {
		decision := rest.allow with input as {"principal": operator, "action": action, "resource": "approval-1"}
			with data.rules as rules_mock
		decision.allow == true
		"operator-journal-approval" in rest.allowed_reasons with input as {"principal": operator, "action": action, "resource": "approval-1"}
			with data.rules as rules_mock
	}
}

test_service_accounts_may_not_read_or_decide_journal_approvals if {
	every p in [edge, services_m2m] {
		every action in {"ledger.approval.read", "ledger.approval.decide"} {
			rest.allow == false with input as {"principal": p, "action": action, "resource": "approval-1"}
				with data.rules as rules_mock
		}
	}
}

test_wrong_role_may_not_read_or_decide_journal_approvals if {
	every action in {"ledger.approval.read", "ledger.approval.decide"} {
		rest.allow == false with input as {"principal": no_role, "action": action, "resource": "approval-1"}
			with data.rules as rules_mock
	}
}

# Known-positive that the base policy and the extension are both loaded: a negative suite would
# pass vacuously without them. operator-ledger-write is the EXTENSION's reason, so its presence
# proves the ext; the matrix-mock wiring is proven by the edge denials flipping red under
# falsification (without the prohibition, matrix-allows admits the edge).
test_extension_is_loaded if {
	"operator-ledger-write" in rest.allowed_reasons with input as {"principal": operator, "action": "ledger.replay"}
		with data.rules as rules_mock
}

# --- #14058: synthetic seed identity for the account-overview journey fixture ---
# ROLE_API only (the seed must pass postJournal's RBAC); the identity rule is its whole grant.

ledger_seed_m2m := {"service_account": true, "client_id": "openbank-synthetic-ledger-seed", "type": "HUMAN", "id": "service-account-openbank-synthetic-ledger-seed", "roles": ["ROLE_API"]}

test_ledger_seed_may_create_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": ledger_seed_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"synthetic-ledger-seed-post" in rest.allowed_reasons with input as {"principal": ledger_seed_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_ledger_seed_may_not_perform_any_other_ledger_action if {
	every action in {"ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft", "ledger.read", "ledger.list", "ledger.close.inspect"} {
		rest.allow == false with input as {"principal": ledger_seed_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_ledger_seed_identity_rule_does_not_admit_the_shared_client if {
	not "synthetic-ledger-seed-post" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

transfer_verifier_m2m := {"service_account": true, "client_id": "openbank-synthetic-transfer-verifier", "type": "HUMAN", "id": "service-account-openbank-synthetic-transfer-verifier", "roles": ["ROLE_API"]}

test_transfer_verifier_can_only_read_its_proof if {
	decision := rest.allow with input as {"principal": transfer_verifier_m2m, "action": "ledger.synthetic-transfer.prove"}
		with data.rules as rules_mock
	decision.allow == true
	every action in {"ledger.read", "ledger.list", "ledger.create", "ledger.reverse"} {
		rest.allow == false with input as {"principal": transfer_verifier_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_transfer_proof_rejects_other_machine_identity if {
	rest.allow == false with input as {"principal": services_m2m, "action": "ledger.synthetic-transfer.prove"}
		with data.rules as rules_mock
}

# --- #10486: interest-service's own machine identity (ROLE_API only) ---
# The identity carries ROLE_API and nothing else, exactly as the realm template grants it. The
# matrix mock grants ROLE_OPERATOR only, so no role-based reason can admit these principals: the
# identity rule is the whole grant, and everything else must deny.

interest_m2m := {"service_account": true, "client_id": "openbank-interest", "type": "HUMAN", "id": "service-account-openbank-interest", "roles": ["ROLE_API"]}

# Any OTHER service account holding ROLE_API. LedgerResource.postJournal now admits ROLE_API at the
# RBAC layer, so OPA is the only thing between this principal and a book-of-record write.
other_role_api_sa := {"service_account": true, "client_id": "openbank-mcp-service", "type": "HUMAN", "id": "service-account-openbank-mcp-service", "roles": ["ROLE_API"]}

no_role := {"service_account": false, "type": "HUMAN", "id": "u-nobody", "roles": []}

test_interest_may_create_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": interest_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"service-interest-ledger-post" in rest.allowed_reasons with input as {"principal": interest_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_interest_may_not_perform_any_other_ledger_action if {
	every action in {"ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": interest_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_interest_may_not_create_a_transaction if {
	rest.allow == false with input as {"principal": interest_m2m, "action": "transaction.create"}
		with data.rules as rules_mock
}

# The must-DENY that proves the RBAC widening stays narrow: remove the principal.id line from
# service-interest-ledger-post and this goes red.
test_other_role_api_service_account_may_not_create if {
	rest.allow == false with input as {"principal": other_role_api_sa, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_no_role_principal_may_not_create if {
	rest.allow == false with input as {"principal": no_role, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_interest_identity_rule_does_not_admit_the_shared_client if {
	not "service-interest-ledger-post" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

# --- #10486 batch 1: lending-service and clearing-service own identities (ROLE_API only) ---

lending_m2m := {"service_account": true, "client_id": "openbank-lending", "type": "HUMAN", "id": "service-account-openbank-lending", "roles": ["ROLE_API"]}

clearing_m2m := {"service_account": true, "client_id": "openbank-clearing", "type": "HUMAN", "id": "service-account-openbank-clearing", "roles": ["ROLE_API"]}

test_lending_may_create_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": lending_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"service-lending-ledger-post" in rest.allowed_reasons with input as {"principal": lending_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_clearing_may_create_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": clearing_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"service-clearing-ledger-post" in rest.allowed_reasons with input as {"principal": clearing_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

test_batch1_identities_may_not_perform_any_other_ledger_action if {
	every p in [lending_m2m, clearing_m2m] {
		every action in {"ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
			rest.allow == false with input as {"principal": p, "action": action}
				with data.rules as rules_mock
		}
	}
}

# Each identity rule admits exactly its own principal — never another per-service client, never
# the shared one. Remove a principal.id line and one of these goes red.
test_batch1_identity_rules_do_not_cross_admit if {
	not "service-lending-ledger-post" in rest.allowed_reasons with input as {"principal": clearing_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	not "service-clearing-ledger-post" in rest.allowed_reasons with input as {"principal": lending_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	not "service-lending-ledger-post" in rest.allowed_reasons with input as {"principal": interest_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	not "service-clearing-ledger-post" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

# --- ledger.close.participate: day-close participation (ADR-0342 D2, #13167) ---

participate(p, participant) := {
	"principal": p,
	"action": "ledger.close.participate",
	"resource": {"type": "ledger", "id": participant},
}

test_each_participant_account_may_report_its_own_participant if {
	rest.allow.allow with input as participate(interest_m2m, "interest") with data.rules as rules_mock
	rest.allow.allow with input as participate(lending_m2m, "lending") with data.rules as rules_mock
	"service-close-participation" in rest.allowed_reasons with input as participate(lending_m2m, "lending")
		with data.rules as rules_mock
}

# Remove the `input.resource.id == participant` line and this goes red: an account reports for its
# own participant only.
test_a_participant_account_may_not_report_for_another_participant if {
	not rest.allow.allow with input as participate(interest_m2m, "lending") with data.rules as rules_mock
	not rest.allow.allow with input as participate(lending_m2m, "interest") with data.rules as rules_mock
	not rest.allow.allow with input as participate(lending_m2m, "billing") with data.rules as rules_mock
}

test_participation_rejects_resource_with_wrong_type if {
	not rest.allow.allow with input as {
		"principal": interest_m2m,
		"action": "ledger.close.participate",
		"resource": {"type": "account", "id": "interest"},
	}
		with data.rules as rules_mock
}

test_participation_rejects_legacy_string_resource if {
	not rest.allow.allow with input as {
		"principal": interest_m2m,
		"action": "ledger.close.participate",
		"resource": "interest",
	}
		with data.rules as rules_mock
}

# Nobody else reaches the action: not the shared client, not another ROLE_API account, not staff.
test_no_other_principal_may_participate if {
	every p in [services_m2m, other_role_api_sa, clearing_m2m, operator, edge] {
		every participant in {"interest", "lending", "billing", "treasury"} {
			not rest.allow.allow with input as participate(p, participant) with data.rules as rules_mock
		}
	}
}

# --- #13709: billing-service's own identity reports participation and NOTHING else ---

billing_m2m := {"service_account": true, "client_id": "openbank-billing", "type": "HUMAN", "id": "service-account-openbank-billing", "roles": ["ROLE_API"]}

test_billing_may_report_its_own_participant if {
	rest.allow.allow with input as participate(billing_m2m, "billing") with data.rules as rules_mock
	"service-close-participation" in rest.allowed_reasons with input as participate(billing_m2m, "billing")
		with data.rules as rules_mock
}

test_billing_may_not_report_for_another_participant if {
	every participant in {"interest", "lending", "treasury"} {
		not rest.allow.allow with input as participate(billing_m2m, participant) with data.rules as rules_mock
	}
}

test_billing_fee_action_requires_current_verified_billing_machine if {
	rest.allow.allow with input as {"principal": billing_m2m, "action": "ledger.billing.fee"}
		with data.rules as rules_mock
	every principal in {
		operator,
		services_m2m,
		object.union(billing_m2m, {"client_id": "openbank-other"}),
		object.remove(billing_m2m, ["service_account", "client_id"]),
		object.union(billing_m2m, {"roles": ["ROLE_VIEWER"]}),
	} {
		not rest.allow.allow with input as {"principal": principal, "action": "ledger.billing.fee"}
			with data.rules as rules_mock
	}
}

# Billing's dedicated actions confer no access to the generic journal API.
test_billing_has_no_journal_grant if {
	every action in {"ledger.create", "ledger.reverse", "ledger.read", "ledger.list", "ledger.approve", "ledger.trigger", "ledger.replay", "ledger.close.draft"} {
		not rest.allow.allow with input as {"principal": billing_m2m, "action": action, "resource": "billing"}
			with data.rules as rules_mock
	}
}

# --- #10486 batch 2: transaction-service and settlement-service own identities (ROLE_API only) ---

transaction_m2m := {"service_account": true, "client_id": "openbank-transaction", "type": "HUMAN", "id": "service-account-openbank-transaction", "roles": ["ROLE_API"]}

settlement_m2m := {"service_account": true, "client_id": "openbank-settlement", "type": "HUMAN", "id": "service-account-openbank-settlement", "roles": ["ROLE_API"]}

other_role_api_sa := {"service_account": true, "client_id": "openbank-mcp-service", "type": "HUMAN", "id": "service-account-openbank-mcp-service", "roles": ["ROLE_API"]}

test_transaction_may_create_and_reverse_via_its_identity_rule if {
	every action in {"ledger.create", "ledger.reverse"} {
		decision := rest.allow with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
		decision.allow == true
		"service-transaction-ledger-write" in rest.allowed_reasons with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_settlement_may_create_and_read_via_its_identity_rule if {
	every action in {"ledger.create", "ledger.read"} {
		decision := rest.allow with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
		decision.allow == true
		"service-settlement-ledger-post" in rest.allowed_reasons with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_batch2_identities_denied_every_other_ledger_action if {
	every action in {"ledger.list", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
	}
	every action in {"ledger.reverse", "ledger.list", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": settlement_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# reverseJournal admits ROLE_API at the RBAC layer now: OPA is the whole control for every other
# ROLE_API holder, including the batch-1 ledger posters. Remove the principal.id line from
# service-transaction-ledger-write and this goes red.
test_other_role_api_sa_may_not_reverse_or_create if {
	every p in [other_role_api_sa, lending_m2m, clearing_m2m, interest_m2m] {
		rest.allow == false with input as {"principal": p, "action": "ledger.reverse"}
			with data.rules as rules_mock
	}
	rest.allow == false with input as {"principal": other_role_api_sa, "action": "ledger.create"}
		with data.rules as rules_mock
	rest.allow == false with input as {"principal": other_role_api_sa, "action": "ledger.read"}
		with data.rules as rules_mock
}

test_transaction_may_read_journal_for_record_only_verification if {
	rest.allow with input as {"principal": transaction_m2m, "action": "ledger.read"}
		with data.rules as rules_mock
	"service-transaction-record-only-ledger-read" in rest.allowed_reasons with input as {"principal": transaction_m2m, "action": "ledger.read"}
		with data.rules as rules_mock
	every action in {"ledger.list", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": transaction_m2m, "action": action}
			with data.rules as rules_mock
	}
	rest.allow == false with input as {"principal": other_role_api_sa, "action": "ledger.read"}
		with data.rules as rules_mock
}

test_batch2_identity_rules_do_not_cross_admit if {
	not "service-transaction-ledger-write" in rest.allowed_reasons with input as {"principal": settlement_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	not "service-settlement-ledger-post" in rest.allowed_reasons with input as {"principal": transaction_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	not "service-transaction-ledger-write" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.reverse"}
		with data.rules as rules_mock
	not "service-settlement-ledger-post" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

# --- ADR-0315: treasury-service's own identity (ROLE_API only), ledger.create alone ---

treasury_m2m := {"service_account": true, "client_id": "openbank-treasury", "type": "HUMAN", "id": "service-account-openbank-treasury", "roles": ["ROLE_API"]}

test_treasury_may_create_via_its_identity_rule if {
	decision := rest.allow with input as {"principal": treasury_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
	decision.allow == true
	"service-treasury-ledger-post" in rest.allowed_reasons with input as {"principal": treasury_m2m, "action": "ledger.create"}
		with data.rules as rules_mock
}

# Treasury reverses a deal by posting an offsetting journal, so ledger.reverse stays denied.
test_treasury_identity_may_not_perform_any_other_ledger_action if {
	every action in {"ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": treasury_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# The rule admits exactly its own principal. Remove its principal.id line and this goes red.
test_treasury_identity_rule_admits_no_other_role_api_account if {
	rest.allow == false with input as {"principal": other_role_api_sa, "action": "ledger.create"}
		with data.rules as rules_mock
	every p in [other_role_api_sa, lending_m2m, clearing_m2m, interest_m2m, services_m2m] {
		not "service-treasury-ledger-post" in rest.allowed_reasons with input as {"principal": p, "action": "ledger.create"}
			with data.rules as rules_mock
	}
}

# --- #13167: treasury-service reports day-close participation for ITS participant only ---

test_treasury_may_report_its_own_participant if {
	rest.allow.allow with input as participate(treasury_m2m, "treasury") with data.rules as rules_mock
	"service-close-participation" in rest.allowed_reasons with input as participate(treasury_m2m, "treasury")
		with data.rules as rules_mock
}

# Remove the `input.resource == participant` binding and this goes red.
test_treasury_may_not_report_for_another_participant if {
	every participant in {"interest", "lending", "billing"} {
		not rest.allow.allow with input as participate(treasury_m2m, participant) with data.rules as rules_mock
	}
}

# Nobody else reports for treasury: no other participant's account, no shared client, no staff.
test_no_other_principal_may_report_for_treasury if {
	every p in [interest_m2m, lending_m2m, billing_m2m, services_m2m, other_role_api_sa, clearing_m2m, operator, edge] {
		not rest.allow.allow with input as participate(p, "treasury") with data.rules as rules_mock
	}
}

# Nostro reconciliation (#10896): treasury reads journals + trial balance, and only its own identity.
test_treasury_may_read_the_ledger_for_nostro_reconciliation if {
	every action in {"ledger.list", "ledger.read"} {
		"service-treasury-ledger-read" in rest.allowed_reasons with input as {"principal": treasury_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_treasury_read_rule_admits_no_other_role_api_account if {
	every p in [other_role_api_sa, lending_m2m, clearing_m2m, interest_m2m, services_m2m] {
		every action in {"ledger.list", "ledger.read"} {
			not "service-treasury-ledger-read" in rest.allowed_reasons with input as {"principal": p, "action": action}
				with data.rules as rules_mock
		}
	}
}

# --- ledger.close.inspect: the frozen statutory trial balance (ADR-0337, #12496) ---

inspect_input(p) := {"principal": p, "action": "ledger.close.inspect", "resource": "2026-06-30"}

# Every audience the endpoint had under ledger.read keeps it under its own action.
test_close_inspect_keeps_every_previous_staff_reader if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_VIEWER", "ROLE_AUDITOR"] {
		p := {"type": "HUMAN", "id": "u-staff", "roles": [role]}
		decision := rest.allow with input as inspect_input(p) with data.rules as rules_mock
		decision.allow == true
		"ledger-close-inspect-read" in rest.allowed_reasons with input as inspect_input(p) with data.rules as rules_mock
	}
}

# finrep-service reads the frozen TB through the shared openbank-services client.
test_close_inspect_admits_the_shared_client_finrep_uses if {
	decision := rest.allow with input as inspect_input(services_m2m) with data.rules as rules_mock
	decision.allow == true
	"service-ledger-close-inspect" in rest.allowed_reasons with input as inspect_input(services_m2m) with data.rules as rules_mock
}

# Not a read verb: no base *-read-any rule may reach it implicitly. ROLE_COMPLIANCE
# (compliance-read-any is keyed on `.read`) and a party self-service principal stay denied.
test_close_inspect_is_not_reached_by_base_read_rules if {
	rest.allow == false with input as inspect_input({"type": "HUMAN", "id": "u-comp", "roles": ["ROLE_COMPLIANCE"]})
		with data.rules as rules_mock
	rest.allow == false with input as inspect_input({"type": "HUMAN", "id": "2026-06-30", "roles": ["ROLE_CUSTOMER"]})
		with data.rules as rules_mock
}

# Machines other than the shared client: denied, including ones holding a staff role, and
# including every identity that holds ledger.read today (settlement, treasury).
test_close_inspect_denies_every_other_machine if {
	every p in [
		edge,
		other_role_api_sa,
		settlement_m2m,
		treasury_m2m,
		{"type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]},
		{"type": "HUMAN", "id": "service-account-openbank-x", "roles": ["ROLE_VIEWER", "ROLE_AUDITOR", "ROLE_ADMIN"]},
	] {
		rest.allow == false with input as inspect_input(p) with data.rules as rules_mock
	}
}

# The narrowing is one-directional: holding ledger.close.inspect grants no other ledger action.
# The shared client keeps its pre-existing reads (service-ledger-read) and gains nothing else.
test_close_inspect_grant_reaches_no_write if {
	every action in {"ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft"} {
		rest.allow == false with input as {"principal": services_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# --- ledger.restriction.apply: restriction projection (ADR-0397 D5 single machine exception) ---

legal_process_m2m := {"service_account": true, "client_id": "openbank-legal-process", "type": "HUMAN", "id": "service-account-openbank-legal-process", "roles": ["ROLE_API"]}

apply_restriction(p) := {
	"principal": p,
	"action": "ledger.restriction.apply",
	"resource": {"type": "ledger", "id": "00000000-0000-0000-0000-000000000001"},
}

# Remove the service-legal-process-restriction-apply rule and this goes red.
test_legal_process_may_apply_a_restriction_via_its_identity_rule if {
	rest.allow.allow with input as apply_restriction(legal_process_m2m) with data.rules as rules_mock
	"service-legal-process-restriction-apply" in rest.allowed_reasons with input as apply_restriction(legal_process_m2m)
		with data.rules as rules_mock
}

# Exactly one machine identity: every other principal, staff and Balance included, is denied.
test_no_other_principal_may_apply_a_restriction if {
	every p in [services_m2m, other_role_api_sa, balance_m2m, transaction_m2m, settlement_m2m, treasury_m2m, operator, admin, edge, no_role, anonymous] {
		not rest.allow.allow with input as apply_restriction(p) with data.rules as rules_mock
	}
}

# A principal carrying legal-process's id but another client's azp must not borrow the grant.
# Drop the machine_named client binding and this goes red.
test_legal_process_apply_grant_is_bound_to_its_client_id if {
	every cid in ["openbank-services", "openbank-balance", ""] {
		spoof := object.union(legal_process_m2m, {"client_id": cid})
		not rest.allow.allow with input as apply_restriction(spoof) with data.rules as rules_mock
	}
}

# A staff token whose username mimics the service account is not a machine and gets nothing.
test_legal_process_apply_grant_refuses_a_human_named_like_the_service_account if {
	spoof := {"service_account": false, "type": "HUMAN", "id": "service-account-openbank-legal-process", "roles": ["ROLE_API", "ROLE_OPERATOR"]}
	not rest.allow.allow with input as apply_restriction(spoof) with data.rules as rules_mock
}

# The exception is projection only: legal-process reaches no permit, no journal, no other write.
test_legal_process_identity_reaches_nothing_else_on_the_ledger if {
	every action in {"ledger.restriction.inspect", "ledger.restriction.permit", "ledger.restriction.revoke", "ledger.create", "ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.list", "ledger.read", "ledger.close.draft", "ledger.close.participate"} {
		not rest.allow.allow with input as restriction_call(legal_process_m2m, action) with data.rules as rules_mock
	}
}

# --- ledger.restriction.inspect / .permit / .revoke: Balance-funded permits (ADR-0397 D2) ---

balance_m2m := {"service_account": true, "client_id": "openbank-balance", "type": "HUMAN", "id": "service-account-openbank-balance", "roles": ["ROLE_API"]}

balance_restriction_actions := {"ledger.restriction.inspect", "ledger.restriction.permit", "ledger.restriction.revoke"}

restriction_call(p, action) := {
	"principal": p,
	"action": action,
	"resource": {"type": "ledger", "id": "00000000-0000-0000-0000-000000000002"},
}

admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_API"]}

anonymous := {"type": "ANONYMOUS", "id": "anonymous", "roles": []}

# Remove the service-balance-restriction-permit rule and this goes red.
test_balance_may_inspect_permit_and_revoke_via_its_identity_rule if {
	every action in balance_restriction_actions {
		rest.allow.allow with input as restriction_call(balance_m2m, action) with data.rules as rules_mock
		"service-balance-restriction-permit" in rest.allowed_reasons with input as restriction_call(balance_m2m, action)
			with data.rules as rules_mock
	}
}

# The rule admits exactly its own principal. Drop its machine_named binding and this goes red.
test_no_other_principal_may_use_the_balance_restriction_actions if {
	every p in [services_m2m, other_role_api_sa, transaction_m2m, settlement_m2m, treasury_m2m, legal_process_m2m, operator, admin, edge, no_role, anonymous] {
		every action in balance_restriction_actions {
			not rest.allow.allow with input as restriction_call(p, action) with data.rules as rules_mock
		}
	}
}

# A renamed principal with balance's id but another client's azp must not borrow the grant.
test_balance_grant_is_bound_to_its_client_id if {
	spoof := object.union(balance_m2m, {"client_id": "openbank-services"})
	not rest.allow.allow with input as restriction_call(spoof, "ledger.restriction.permit") with data.rules as rules_mock
}

# Balance's identity reaches nothing else on the ledger: not the owner's projection, no journal.
test_balance_identity_may_not_apply_a_restriction_or_post if {
	every action in {"ledger.restriction.apply", "ledger.create", "ledger.reverse", "ledger.trigger", "ledger.replay", "ledger.approve", "ledger.close.draft", "ledger.close.participate"} {
		not rest.allow.allow with input as restriction_call(balance_m2m, action) with data.rules as rules_mock
	}
}

# Four-eyes on revoke (ADR-0155): exempt for Balance's identity only, because Balance revokes
# solely inside its own maker/checker release. Drop the exemption and the first test goes red.
four_eyes_mock := object.union(rules_mock, {
	"money_path_services": ["openbank-ledger-service"],
	"money_path_action_prefixes": {"ledger": ["ledger"]},
	"four_eyes": {
		"verbs": ["revoke"],
		"exemptions": {"ledger.restriction.revoke": ["service-account-openbank-balance"]},
	},
})

test_balance_revoke_is_exempt_from_four_eyes if {
	decision := rest.allow with input as restriction_call(balance_m2m, "ledger.restriction.revoke")
		with data.rules as four_eyes_mock
	decision.allow == true
	not decision.attributes.four_eyes_required
}

test_revoke_stays_four_eyes_for_any_other_caller if {
	rest.four_eyes_required with input as restriction_call(services_m2m, "ledger.restriction.revoke")
		with data.rules as four_eyes_mock
}

# --- factoring (sandbox): its own identity, ledger.create + ledger.read and nothing else ---

factoring_m2m := {"service_account": true, "client_id": "openbank-factoring", "type": "HUMAN", "id": "service-account-openbank-factoring", "roles": ["ROLE_API"]}

test_factoring_may_create_and_read_via_its_identity_rule if {
	every action in {"ledger.create", "ledger.read"} {
		decision := rest.allow with input as {"principal": factoring_m2m, "action": action}
			with data.rules as rules_mock
		decision.allow == true
		rest.allowed_reasons == {"service-factoring-ledger-write"} with input as {"principal": factoring_m2m, "action": action}
			with data.rules as rules_mock
	}
}

test_factoring_may_not_perform_any_other_ledger_action if {
	every action in {
		"ledger.reverse", "ledger.list", "ledger.trigger", "ledger.replay", "ledger.approve",
		"ledger.close.draft", "ledger.close.participate", "ledger.close.inspect",
		"ledger.restriction.apply", "ledger.restriction.permit", "ledger.restriction.inspect", "ledger.restriction.revoke",
		"ledger.synthetic-transfer.prove",
	} {
		rest.allow == false with input as {"principal": factoring_m2m, "action": action}
			with data.rules as rules_mock
	}
}

# The grant binds the verified client to the account name: neither half is enough alone.
test_factoring_grant_needs_both_name_and_client if {
	every p in [
		object.union(factoring_m2m, {"client_id": "openbank-services"}),
		object.union(factoring_m2m, {"id": "service-account-openbank-other"}),
		{"service_account": false, "type": "HUMAN", "id": "service-account-openbank-factoring", "roles": ["ROLE_API"]},
	] {
		every action in {"ledger.create", "ledger.read"} {
			rest.allow == false with input as {"principal": p, "action": action}
				with data.rules as rules_mock
		}
	}
}
