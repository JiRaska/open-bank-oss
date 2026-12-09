# SPDX-License-Identifier: Apache-2.0
# Unit tests for fraud_rest_ext.rego (#3734 — edge/M2M write tightening).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego, and `opa test <dir>`
# would try to load it as data and die with a merge error):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/fraud-service/fraud_rest_ext.rego \
#            openbank-infra/gitops/components/fraud-service/fraud_rest_ext_test.rego
#
# Do NOT add another service's *_rest_ext.rego to the same invocation: they all extend the
# same package and would cross-contaminate allowed_reasons (issue #1797 follow-up 2).
#
# The core cases assert the FINAL decision: the matrix mock deliberately grants ROLE_OPERATOR
# fraud.score, so for the edge principal a reason (matrix-allows) still FIRES — only the
# prohibition at the allow head vetoes it. Asserting count(allowed_reasons) == 0 would test
# the wrong layer.

package openbank.rest_test

import data.openbank.rest

# The mock GRANTS fraud.score to ROLE_OPERATOR on purpose: the prohibition must beat a live
# matrix grant, or it is decoration.
rules_mock := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"fraud.score",
		"fraud.review.read",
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

delegation_m2m := {"service_account": true, "client_id": "openbank-delegation", "type": "HUMAN", "id": "service-account-openbank-delegation", "roles": ["ROLE_API"]}

# --- the regressions this file exists to prevent ---

test_edge_may_not_score_despite_matrix_grant if {
	rest.allow == false with input as {"principal": edge, "action": "fraud.score"}
		with data.rules as rules_mock
}

test_prohibition_fires_for_edge_on_score if {
	rest.prohibited with input as {"principal": edge, "action": "fraud.score"}
		with data.rules as rules_mock
}

# The prohibition must NOT catch the shared client: fx-service's scoring call is the whole
# reason the graduated identity-scoped rule exists — that is exactly why this veto is
# edge-scoped and not interest's all-service-accounts shape (#3734).
test_shared_m2m_may_score_via_identity_rule if {
	decision := rest.allow with input as {"principal": services_m2m, "action": "fraud.score"}
		with data.rules as rules_mock
	decision.allow == true
	"service-fraud-scoring" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "fraud.score"}
		with data.rules as rules_mock
}

test_shared_m2m_no_longer_admitted_via_role_only_reason if {
	# The ext reason no longer fires for a service-account principal.
	not "operator-fraud-write" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "fraud.score"}
		with data.rules as rules_mock
}

test_delegation_m2m_may_score_via_its_own_identity if {
	decision := rest.allow with input as {"principal": delegation_m2m, "action": "fraud.score"}
		with data.rules as rules_mock
	decision.allow == true
	"service-delegation-fraud-scoring" in rest.allowed_reasons with input as {"principal": delegation_m2m, "action": "fraud.score"}
		with data.rules as rules_mock
}

# --- what must keep working ---

test_operator_may_score if {
	decision := rest.allow with input as {"principal": operator, "action": "fraud.score"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-fraud-write" in rest.allowed_reasons with input as {"principal": operator, "action": "fraud.score"}
		with data.rules as rules_mock
}

# Known-positive that the base policy and the extension are both loaded: a negative suite would
# pass vacuously without them. operator-fraud-write is the EXTENSION's reason, so its presence
# proves the ext; the matrix-mock wiring is proven by test_edge_may_not_score's red state under
# falsification (without the prohibition, matrix-allows admits the edge).
test_extension_is_loaded if {
	"operator-fraud-write" in rest.allowed_reasons with input as {"principal": operator, "action": "fraud.score"}
		with data.rules as rules_mock
}

# Review reads must be denied at the final decision even when the generic role
# rule (or a future matrix grant) independently admits them.
test_machine_review_queue_denied if {
	every principal in [
		edge,
		services_m2m,
		delegation_m2m,
		{"type": "HUMAN", "id": "unknown-marker", "roles": ["ROLE_OPERATOR"]},
		{"type": "HUMAN", "id": "invalid-marker", "roles": ["ROLE_OPERATOR"], "service_account": "false"},
		{"type": "HUMAN", "id": "renamed-machine", "roles": ["ROLE_OPERATOR"], "service_account": true},
		{"type": "HUMAN", "id": "renamed-admin", "roles": ["ROLE_ADMIN"], "service_account": true},
	] {
		rest.allow == false with input as {"principal": principal, "action": "fraud.review.read"}
			with data.rules as rules_mock
	}
}

test_verified_staff_review_queue_allowed if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_COMPLIANCE"] {
		principal := {"type": "HUMAN", "id": "staff", "roles": [role], "service_account": false}
		decision := rest.allow with input as {"principal": principal, "action": "fraud.review.read"}
			with data.rules as rules_mock
		decision.allow == true
	}
}

test_review_veto_preserves_other_machine_reads if {
	decision := rest.allow with input as {"principal": services_m2m, "action": "unrelated.read"}
		with data.rules as rules_mock
	decision.allow == true
}

# --- ADR-0347 threshold-set administration ---

test_risk_and_compliance_may_administer_thresholds if {
	every role in ["ROLE_RISK", "ROLE_COMPLIANCE"] {
		principal := {"type": "HUMAN", "id": "risk-staff", "roles": [role], "service_account": false}
		every action in ["fraud.thresholds.propose", "fraud.thresholds.decide", "fraud.thresholds.read"] {
			decision := rest.allow with input as {"principal": principal, "action": action}
				with data.rules as rules_mock
			decision.allow == true
		}
	}
}

# The blanket operator-fraud-write reason must not reach the threshold set: changing a fraud
# control's figures is not an ops action.
test_operator_may_not_change_thresholds if {
	every action in ["fraud.thresholds.propose", "fraud.thresholds.decide"] {
		rest.allow == false with input as {"principal": operator, "action": action}
			with data.rules as rules_mock
	}
}

test_machine_may_not_touch_thresholds if {
	every principal in [
		edge,
		services_m2m,
		{"type": "HUMAN", "id": "renamed-risk", "roles": ["ROLE_RISK"], "service_account": true},
	] {
		every action in ["fraud.thresholds.propose", "fraud.thresholds.decide", "fraud.thresholds.read"] {
			rest.allow == false with input as {"principal": principal, "action": action}
				with data.rules as rules_mock
		}
	}
}
