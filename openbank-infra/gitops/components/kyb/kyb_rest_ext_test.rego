# SPDX-License-Identifier: Apache-2.0
package openbank.rest_test

import rego.v1

import data.openbank.rest

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}

staff := {"service_account": false, "type": "HUMAN", "id": "alice", "roles": ["ROLE_KYC"]}

shared := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

test_edge_may_start_a_case if {
	"edge-service-kyb" in rest.allowed_reasons with input as {"principal": edge, "action": "kyb.case.start"}
}

test_edge_may_not_resolve_a_review if {
	not "edge-service-kyb" in rest.allowed_reasons with input as {"principal": edge, "action": "kyb.case.review.resolve"}
}

test_staff_may_resolve_a_review if {
	"operator-kyb-review" in rest.allowed_reasons with input as {"principal": staff, "action": "kyb.case.review.resolve"}
}

test_shared_service_account_gets_no_kyb_reason_from_this_file if {
	not "operator-kyb-review" in rest.allowed_reasons with input as {"principal": shared, "action": "kyb.case.reject"}
	not "edge-service-kyb" in rest.allowed_reasons with input as {"principal": shared, "action": "kyb.case.reject"}
}

# ADR-0284 D5. A beneficial-ownership extract is personal data about third parties who are not the
# caller: the analyst working the review queue may read it, the customer edge may not. The second
# case is the one worth a test — it holds only because kyb.ubo.read is absent from an enumerated
# list, and an enumeration is exactly the thing a later edit widens by accident.
test_staff_may_read_beneficial_owners if {
	"operator-kyb-review" in rest.allowed_reasons with input as {"principal": staff, "action": "kyb.ubo.read"}
}

test_edge_may_not_read_beneficial_owners if {
	not "edge-service-kyb" in rest.allowed_reasons with input as {"principal": edge, "action": "kyb.ubo.read"}
}

# Business-contract spec (W2): the customer answers the AML questionnaire, makes the declarations and
# accepts/signs the agreement through the edge only. A shared backend service account gets none of it.
test_edge_may_drive_the_agreement_steps if {
	every action in {"kyb.case.questionnaire", "kyb.case.declarations", "kyb.case.agreement"} {
		"edge-service-kyb" in rest.allowed_reasons with input as {"principal": edge, "action": action}
	}
}

test_shared_service_account_may_not_drive_the_agreement_steps if {
	every action in {"kyb.case.questionnaire", "kyb.case.declarations", "kyb.case.agreement"} {
		not "edge-service-kyb" in rest.allowed_reasons with input as {"principal": shared, "action": action}
		not "operator-kyb-review" in rest.allowed_reasons with input as {"principal": shared, "action": action}
	}
}

test_statutory_representation_uses_distinct_staff_and_machine_grants if {
	staff_publisher := {"service_account": false, "type": "HUMAN", "id": "test-kyc", "roles": ["ROLE_KYC"]}
	delegation := {"service_account": true, "client_id": "openbank-delegation", "type": "HUMAN", "id": "service-account-openbank-delegation", "roles": ["ROLE_API"]}
	shared := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR", "ROLE_API"]}
	operator := {"service_account": false, "type": "HUMAN", "id": "test-operator", "roles": ["ROLE_OPERATOR"]}
	rest.allow.allow with input as {"principal": staff_publisher, "action": "kyb.statutory-representation.publish"}
	not rest.allow.allow with input as {"principal": operator, "action": "kyb.statutory-representation.publish"}
	rest.allow.allow with input as {"principal": delegation, "action": "kyb.statutory-representation.inspect"}
	not rest.allow.allow with input as {"principal": delegation, "action": "kyb.statutory-representation.publish"}
	not rest.allow.allow with input as {"principal": staff_publisher, "action": "kyb.statutory-representation.inspect"}
	not rest.allow.allow with input as {"principal": shared, "action": "kyb.statutory-representation.inspect"}
}

factoring := {
	"type": "HUMAN",
	"id": "service-account-openbank-factoring",
	"roles": ["ROLE_API"],
	"service_account": true,
	"client_id": "openbank-factoring",
}

test_factoring_can_only_read_the_minimal_identity if {
	rest.allowed_reasons == {"factoring-inspects-entity-registration"} with input as {"principal": factoring, "action": "kyb.factoring-identity.read"}
	count(rest.allowed_reasons) == 0 with input as {"principal": factoring, "action": "kyb.case.read"}
}

test_no_other_identity_can_read_factoring_evidence if {
	every caller in [
		staff, shared, edge,
		object.union(staff, {"roles": ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_COMPLIANCE", "ROLE_API"]}),
		object.union(factoring, {"id": "service-account-openbank-other"}),
		object.union(factoring, {"client_id": "openbank-other"}),
		object.union(factoring, {"service_account": false}),
		object.union(factoring, {"roles": []}),
		object.remove(factoring, ["client_id"]),
		object.remove(factoring, ["service_account"]),
	] {
		count(rest.allowed_reasons) == 0 with input as {"principal": caller, "action": "kyb.factoring-identity.read"}
	}
}
