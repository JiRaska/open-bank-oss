# SPDX-License-Identifier: Apache-2.0
# Unit tests for sca_rest_ext.rego (#3734 — edge/M2M write tightening).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego, and `opa test <dir>`
# would try to load it as data and die with a merge error):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/sca/sca_rest_ext.rego \
#            openbank-infra/gitops/components/sca/sca_rest_ext_test.rego
#
# Do NOT add another service's *_rest_ext.rego to the same invocation: they all extend the
# same package and would cross-contaminate allowed_reasons (issue #1797 follow-up 2).
#
# SCA differs from interest/balance/ledger/fraud: the edge IS a legitimate SCA writer (the
# customer ceremony runs through it) and base rest.rego's edge-service-notification covers
# device.* — so the core cases here pin the identity-scoped M2M rules and the ROLE-ONLY path
# being closed, not a blanket M2M write denial. rules.yaml grants no scaChallenge.*/device.*
# write to ROLE_OPERATOR, so the matrix mock carries only device.list.

package openbank.rest_test

import data.openbank.rest

rules_mock := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"device.list",
	]}}},
	"money_path_services": [],
	"money_path_action_prefixes": {},
	"four_eyes": {"verbs": [], "actions": []},
	"feature_flags": {"prohibited_flag_combinations": [], "money_path_flags": []},
	"shared_m2m_write_prohibition": {"reasons": []},
	"scoped_sca_consumers": [{
		"principal": "service-account-openbank-pension",
		"actions": ["scaChallenge.consume"],
		"purposes": ["APPROVAL"],
		"approval_request_prefix": "pension-",
	}],
}

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

services_m2m := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

delegation := {"service_account": true, "client_id": "openbank-delegation", "type": "HUMAN", "id": "service-account-openbank-delegation", "roles": ["ROLE_API"]}

test_only_named_delegation_consumes_statutory_approval if {
	decision := rest.allow with input as {"principal": delegation, "action": "scaChallenge.consume.statutory"}
		with data.rules as rules_mock
	decision.allow == true
	not rest.allow.allow with input as {"principal": services_m2m, "action": "scaChallenge.consume.statutory"}
		with data.rules as rules_mock
	not rest.allow.allow with input as {"principal": operator, "action": "scaChallenge.consume.statutory"}
		with data.rules as rules_mock
	not rest.allow.allow with input as {"principal": delegation, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

# --- the regressions this file exists to prevent ---

test_shared_m2m_may_consume_via_identity_rule if {
	# delegation-service (grant-accept) and document-service (DOCUMENT_SIGNING, ADR-0169)
	# consume challenges via the shared client. Without this grant the operator-sca-write
	# exclusion would 403 both ceremonies — this is the test that pins the ordering.
	decision := rest.allow with input as {"principal": services_m2m, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
	decision.allow == true
	"service-sca-shared-client-m2m" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

test_shared_m2m_may_read_challenge if {
	"service-sca-shared-client-m2m" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "scaChallenge.read"}
		with data.rules as rules_mock
}

test_edge_ceremony_actions_still_work if {
	"service-sca-edge-m2m" in rest.allowed_reasons with input as {"principal": edge, "action": "scaChallenge.initiate"}
		with data.rules as rules_mock
	"service-sca-edge-m2m" in rest.allowed_reasons with input as {"principal": edge, "action": "scaChallenge.decide"}
		with data.rules as rules_mock
	"service-sca-edge-m2m" in rest.allowed_reasons with input as {"principal": edge, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

test_edge_may_enroll_device_via_base_rule if {
	# Base edge-service-notification (device.* family) — NOT the sca ext — carries this.
	# The test pins the assumption the ext's non-duplication stance relies on.
	decision := rest.allow with input as {"principal": edge, "action": "device.enroll"}
		with data.rules as rules_mock
	decision.allow == true
	"edge-service-notification" in rest.allowed_reasons with input as {"principal": edge, "action": "device.enroll"}
		with data.rules as rules_mock
}

# --- the role-only hole, now closed ---

test_edge_may_not_verify_via_role_only_path if {
	# scaChallenge.verify is human-channel-only by design; no identity rule covers it for
	# any M2M principal, and the matrix grants nothing. Base default-deny must answer.
	rest.allow == false with input as {"principal": edge, "action": "scaChallenge.verify"}
		with data.rules as rules_mock
}

test_shared_m2m_may_not_decide if {
	rest.allow == false with input as {"principal": services_m2m, "action": "scaChallenge.decide"}
		with data.rules as rules_mock
}

test_shared_m2m_no_longer_admitted_via_role_only_reason if {
	not "operator-sca-write" in rest.allowed_reasons with input as {"principal": services_m2m, "action": "scaChallenge.verify"}
		with data.rules as rules_mock
}

test_edge_no_longer_admitted_via_role_only_reason if {
	not "operator-sca-write" in rest.allowed_reasons with input as {"principal": edge, "action": "scaChallenge.verify"}
		with data.rules as rules_mock
}

# --- what must keep working ---

test_operator_may_verify if {
	decision := rest.allow with input as {"principal": operator, "action": "scaChallenge.verify"}
		with data.rules as rules_mock
	decision.allow == true
	"operator-sca-write" in rest.allowed_reasons with input as {"principal": operator, "action": "scaChallenge.verify"}
		with data.rules as rules_mock
}

test_operator_may_enroll_on_behalf if {
	"operator-sca-write" in rest.allowed_reasons with input as {"principal": operator, "action": "device.enroll"}
		with data.rules as rules_mock
}

# Known-positive that the extension is loaded (operator-sca-write is its reason); the base
# wiring is proven by test_edge_may_enroll_device_via_base_rule above.
test_extension_is_loaded if {
	"operator-sca-write" in rest.allowed_reasons with input as {"principal": operator, "action": "scaChallenge.initiate"}
		with data.rules as rules_mock
}

revocation_rules := object.union(rules_mock, {
	"money_path_services": ["openbank-sca-service"],
	"money_path_action_prefixes": {"sca": ["device", "scaChallenge"]},
	"four_eyes": {"verbs": ["revoke"], "actions": []},
})

# The bank's own app session, as AuthorizeInterceptor reports it.
app_session := {"token_azp": "openbank-app", "token_act": false}

self_revocation(attributes) := {
	"principal": {"service_account": false, "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
	"action": "device.revoke",
	"resource": {"id": "party-owner"},
	"attributes": attributes,
}

# An exchanged or delegated token, a token issued to another client, or a PEP that reports neither
# gets no self-revocation grant and no four-eyes exemption.
test_customer_device_revocation_requires_the_app_session if {
	every attributes in [
		{"token_azp": "openbank-app", "token_act": true},
		{"token_azp": "some-mcp-client", "token_act": false},
		{"token_azp": "openbank-app"},
		{"token_act": false},
		{},
	] {
		not rest.allow.allow with input as self_revocation(attributes)
			with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
		not rest.four_eyes_exempt with input as self_revocation(attributes)
			with data.rules as revocation_rules
	}

	# The control: the same request from the app session is allowed.
	decision := rest.allow with input as self_revocation(app_session)
		with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
	decision.allow == true
}

# Both realm clients, with and without the PEP's marker, holding every role a realm gives them.
machine_callers := [principal |
	some client in ["openbank-edge", "openbank-services", "openbank-pension"]
	some marker in [{"service_account": true, "client_id": client}, {}]
	principal := object.union(
		{"id": sprintf("service-account-%s", [client]), "type": "HUMAN", "roles": ["ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN"]},
		marker,
	)
]

test_no_machine_revokes_a_device if {
	count(machine_callers) == 6
	every principal in machine_callers {
		not rest.allow.allow with input as {"principal": principal, "action": "device.revoke", "resource": {"id": "party-owner"}}
			with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
	}
}

test_edge_still_enrolls_and_lists_devices if {
	every action in {"device.enroll", "device.list"} {
		decision := rest.allow with input as {"principal": machine_callers[0], "action": action, "resource": {"id": "party-owner"}}
			with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
		decision.allow == true
	}
}

test_people_still_revoke_devices if {
	every role in {"ROLE_OPERATOR", "ROLE_ADMIN"} {
		decision := rest.allow with input as {
			"principal": {"service_account": false, "id": "alice", "type": "HUMAN", "roles": [role]},
			"action": "device.revoke",
			"resource": {"id": "party-owner"},
		}
			with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
		decision.allow == true
	}
	customer := rest.allow with input as self_revocation(app_session)
		with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
	customer.allow == true
}

# Only customer self-revocation is exempt from the money-path obligation.
test_customer_can_request_own_device_revocation if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
		"action": "device.revoke",
		"resource": {"id": "party-owner"},
		"attributes": app_session,
	}
		with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
	decision.allow == true
}

test_customer_cannot_request_foreign_device_revocation if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
		"action": "device.revoke",
		"resource": {"id": "party-other"},
		"attributes": app_session,
	}
		with data.rules as revocation_rules
}

test_customer_owner_device_revocation_does_not_require_four_eyes if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
		"action": "device.revoke",
		"resource": {"id": "party-owner"},
		"attributes": app_session,
	}
		with data.rules as revocation_rules with data.openbank.bundle as {"version": "test"}
	decision.allow == true
	not decision.attributes.four_eyes_required
}

test_staff_with_customer_role_still_requires_four_eyes_for_own_device if {
	rest.four_eyes_required with input as {
		"principal": {"service_account": false, "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER", "ROLE_OPERATOR"]},
		"action": "device.revoke",
		"resource": {"id": "party-owner"},
		"attributes": app_session,
	}
		with data.rules as revocation_rules
}

test_service_principal_cannot_revoke_customer_device_via_self_rule if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "party-owner", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
		"action": "device.revoke",
		"resource": {"id": "party-owner"},
		"attributes": app_session,
	}
		with data.rules as revocation_rules
}

# --- operator-approval queue is human-operator only (#10041 slice 10) ---

test_operator_may_read_approval_queue if {
	decision := rest.allow with input as {"principal": operator, "action": "scaChallenge.approval.read"}
		with data.rules as rules_mock
	decision.allow == true
}

test_operator_may_decide_approval if {
	decision := rest.allow with input as {"principal": operator, "action": "scaChallenge.approval.decide", "resource": {"type": "scaChallenge", "id": "a-1"}}
		with data.rules as rules_mock
	decision.allow == true
}

test_shared_m2m_may_not_read_approval_queue if {
	rest.allow == false with input as {"principal": services_m2m, "action": "scaChallenge.approval.read"}
		with data.rules as rules_mock
}

test_edge_may_not_read_approval_queue if {
	rest.allow == false with input as {"principal": edge, "action": "scaChallenge.approval.read"}
		with data.rules as rules_mock
}

test_shared_m2m_may_not_decide_approval if {
	rest.allow == false with input as {"principal": services_m2m, "action": "scaChallenge.approval.decide", "resource": {"type": "scaChallenge", "id": "a-1"}}
		with data.rules as rules_mock
}

test_edge_may_not_decide_approval if {
	rest.allow == false with input as {"principal": edge, "action": "scaChallenge.approval.decide", "resource": {"type": "scaChallenge", "id": "a-1"}}
		with data.rules as rules_mock
}

# --- ADR-0335 D1: pension-service is a consume-only scoped consumer ---

pension := {"service_account": true, "client_id": "openbank-pension", "type": "HUMAN", "id": "service-account-openbank-pension", "roles": ["ROLE_API"]}

other_sa := {"service_account": true, "client_id": "openbank-billing", "type": "HUMAN", "id": "service-account-openbank-billing", "roles": ["ROLE_API"]}

agent := {"service_account": true, "client_id": "openbank-pension", "type": "AI_AGENT", "id": "service-account-openbank-pension", "roles": ["ROLE_API"]}

kc_mcp := {"service_account": true, "client_id": "openbank-keycloak-mcp", "type": "HUMAN", "id": "service-account-openbank-keycloak-mcp", "roles": ["ROLE_API"]}

rules_with_kc_mcp := object.union(rules_mock, {"scoped_sca_consumers": array.concat(rules_mock.scoped_sca_consumers, [{
	"principal": "service-account-openbank-keycloak-mcp",
	"actions": ["scaChallenge.initiate", "scaChallenge.consume"],
	"purposes": ["MCP_CLIENT_CONNECT"],
	"approval_request_prefix": "mcp-connect:",
}])})

test_pension_may_consume if {
	decision := rest.allow with input as {"principal": pension, "action": "scaChallenge.consume", "resource": {"type": "scaChallenge", "id": "c-1"}}
		with data.rules as rules_mock
	decision.allow == true
	"service-sca-scoped-consumer" in rest.allowed_reasons with input as {"principal": pension, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

test_pension_may_do_nothing_else if {
	every action in {
		"scaChallenge.initiate", "scaChallenge.read", "scaChallenge.verify", "scaChallenge.decide",
		"scaChallenge.approval.read", "scaChallenge.approval.decide",
		"device.enroll", "device.list", "device.revoke",
	} {
		rest.allow == false with input as {"principal": pension, "action": action, "resource": {"type": "party", "id": "p-1"}}
			with data.rules as rules_mock
	}
}

test_other_service_account_may_not_consume if {
	rest.allow == false with input as {"principal": other_sa, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

test_pension_id_as_ai_agent_may_not_consume if {
	# The rule keys on a HUMAN-classified client_credentials token; an agent presenting the
	# same id is a different principal type and gets nothing.
	rest.allow == false with input as {"principal": agent, "action": "scaChallenge.consume"}
		with data.rules as rules_mock
}

test_pension_denied_when_not_declared if {
	# The grant exists only because the data declares it: an empty register denies.
	rest.allow == false with input as {"principal": pension, "action": "scaChallenge.consume"}
		with data.rules as object.union(rules_mock, {"scoped_sca_consumers": []})
}

# --- review of #16672: the scoped grant follows the VERIFIED machine identity, not the name ---

test_scoped_consumer_name_as_person_denied if {
	# A person (service_account == false) whose id equals the declared principal gets nothing.
	every p in [object.union(pension, {"service_account": false}), object.union(kc_mcp, {"service_account": false})] {
		every action in {"scaChallenge.initiate", "scaChallenge.consume"} {
			rest.allow == false with input as {"principal": p, "action": action}
				with data.rules as rules_with_kc_mcp
		}
	}
}

test_scoped_consumer_without_machine_marker_denied if {
	# An input with no service_account marker at all (old PEP, hand-built input) gets nothing.
	every p in [object.remove(pension, ["service_account", "client_id"]), object.remove(kc_mcp, ["service_account", "client_id"])] {
		every action in {"scaChallenge.initiate", "scaChallenge.consume"} {
			rest.allow == false with input as {"principal": p, "action": action}
				with data.rules as rules_with_kc_mcp
		}
	}
}

test_scoped_consumer_with_borrowed_client_id_denied if {
	# The name of one client with another client's verified client_id.
	p := object.union(kc_mcp, {"client_id": "openbank-edge"})
	rest.allow == false with input as {"principal": p, "action": "scaChallenge.consume"}
		with data.rules as rules_with_kc_mcp
}

test_keycloak_mcp_machine_may_initiate_and_consume_only if {
	every action in {"scaChallenge.initiate", "scaChallenge.consume"} {
		"service-sca-scoped-consumer" in rest.allowed_reasons with input as {"principal": kc_mcp, "action": action}
			with data.rules as rules_with_kc_mcp
	}
	every action in {"scaChallenge.read", "scaChallenge.decide", "scaChallenge.verify", "device.enroll"} {
		rest.allow == false with input as {"principal": kc_mcp, "action": action, "resource": {"type": "party", "id": "p-1"}}
			with data.rules as rules_with_kc_mcp
	}
}

receipt_delegation := {
	"service_account": true,
	"client_id": "openbank-delegation",
	"type": "HUMAN",
	"id": "service-account-openbank-delegation",
	"roles": ["ROLE_API"],
}

test_mcp_connect_receipt_requires_the_verified_delegation_machine if {
	action := "scaChallenge.readMcpConnectReceipt"
	decision := rest.allow with input as {"principal": receipt_delegation, "action": action}
		with data.rules as rules_mock
	decision.allow
	every caller in [operator, edge, services_m2m, object.union(receipt_delegation, {"service_account": false})] {
		denied := rest.allow with input as {"principal": caller, "action": action} with data.rules as rules_mock
		not denied.allow
	}
}
