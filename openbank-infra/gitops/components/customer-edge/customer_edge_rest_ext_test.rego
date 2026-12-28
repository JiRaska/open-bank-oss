# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package openbank.rest_test

import data.openbank.rest
import rego.v1

connect_input(action, attrs) := {
	"action": action,
	"principal": {"type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
	"attributes": attrs,
}

test_connect_allows_app_session if {
	every action in {"customer.mcp-connect.read", "customer.mcp-connect.select", "customer.mcp-connect.revoke"} {
		rest.allow with input as connect_input(action, {"token_azp": "openbank-app", "token_act": false})
	}
}

test_connect_denies_other_clients_or_exchanged_tokens if {
	every action in {"customer.mcp-connect.read", "customer.mcp-connect.select", "customer.mcp-connect.revoke"} {
		every attrs in [
			{"token_azp": "third-party-assistant", "token_act": false},
			{"token_azp": "openbank-edge-webauthn", "token_act": false},
			{"token_azp": "openbank-app", "token_act": true},
			{},
		] {
			not rest.allow with input as connect_input(action, attrs)
		}
	}
}

test_native_connect_allows_exact_first_party_app_clients if {
	every action in {"customer.mcp-native-connect.claim", "customer.mcp-native-connect.prove", "customer.mcp-native-connect.read", "customer.mcp-native-connect.select", "customer.mcp-native-connect.connections.read", "customer.mcp-native-connect.connections.revoke", "customer.mcp-native-connect.connections.activity.read"} {
		every client in {"openbank-app", "openbank-edge-webauthn"} {
			rest.allow with input as connect_input(action, {"token_azp": client, "token_act": false})
		}
	}
}

test_native_connect_denies_other_clients_or_actor_context if {
	every action in {"customer.mcp-native-connect.claim", "customer.mcp-native-connect.prove", "customer.mcp-native-connect.read", "customer.mcp-native-connect.select", "customer.mcp-native-connect.connections.read", "customer.mcp-native-connect.connections.revoke", "customer.mcp-native-connect.connections.activity.read"} {
		every attrs in [
			{"token_azp": "third-party-assistant", "token_act": false},
			{"token_azp": "openbank-edge-webauthn", "token_act": true},
			{},
		] {
			not rest.allow with input as connect_input(action, attrs)
		}
	}
}

test_customer_mcp_proposal_admits_exact_first_party_apps if {
	every action in {"customer.mcp-native-proposals.read", "customer.mcp-native-proposals.decide"} {
		every client in {"openbank-app", "openbank-edge-webauthn"} {
			rest.allow with input as connect_input(action, {"token_azp": client, "token_act": false})
		}
	}
}

test_customer_mcp_proposal_denies_external_clients_and_actor_tokens if {
	every action in {"customer.mcp-native-proposals.read", "customer.mcp-native-proposals.decide"} {
		every attrs in [
			{"token_azp": "third-party-assistant", "token_act": false},
			{"token_azp": "openbank-edge-webauthn", "token_act": true},
			{},
		] {
			not rest.allow with input as connect_input(action, attrs)
		}
	}
}

# #16650: a connection's activity is the customer's own record. Only the first-party app session
# reads it — never staff tooling, a service account (the edge's own M2M identity included), an
# exchanged/actor token, or the third-party assistant whose calls the record describes.
activity_action := "customer.mcp-native-connect.connections.activity.read"

test_connection_activity_admits_first_party_app_sessions if {
	every client in {"openbank-app", "openbank-edge-webauthn"} {
		rest.allow with input as connect_input(activity_action, {"token_azp": client, "token_act": false})
	}
}

test_connection_activity_denies_staff_service_accounts_and_assistants if {
	every candidate in [
		{"action": activity_action, "principal": {"type": "HUMAN", "roles": ["ROLE_OPERATOR"]}, "attributes": {"token_azp": "openbank-admin-ui", "token_act": false}},
		{"action": activity_action, "principal": {"type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}, "attributes": {"token_azp": "openbank-edge", "token_act": false}},
		{"action": activity_action, "principal": {"type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}, "attributes": {"token_azp": "openbank-mcp", "token_act": false}},
		{"action": activity_action, "principal": {"type": "AI_AGENT", "roles": []}, "attributes": {"token_azp": "openbank-app", "token_act": false}},
		connect_input(activity_action, {"token_azp": "mcp-hosted-reference", "token_act": false}),
		connect_input(activity_action, {"token_azp": "openbank-app", "token_act": true}),
		connect_input(activity_action, {}),
	] {
		not rest.allow with input as candidate
	}
}

test_mcp_mandate_routes_require_the_first_party_app_session if {
	every action in {"customer.mcp-connect.mandate.read", "customer.mcp-connect.mandate.write"} {
		rest.allow with input as connect_input(action, {"token_azp": "openbank-app", "token_act": false})
		every attrs in [
			{"token_azp": "third-party-assistant", "token_act": false},
			{"token_azp": "openbank-app", "token_act": true},
			{},
		] {
			not rest.allow with input as connect_input(action, attrs)
		}
	}
}

test_protected_account_admits_the_first_party_app_session if {
	every client in {"openbank-app", "openbank-edge-webauthn"} {
		rest.allow with input as connect_input("customer.protectedAccount.read", {"token_azp": client, "token_act": false})
	}
}

test_protected_account_denies_other_clients_and_delegated_tokens if {
	every attrs in [
		{"token_azp": "third-party-assistant", "token_act": false},
		{"token_azp": "openbank-synthetic-retail", "token_act": false},
		{"token_azp": "openbank-app", "token_act": true},
		{"token_azp": "openbank-edge-webauthn", "token_act": true},
		{},
	] {
		not rest.allow with input as connect_input("customer.protectedAccount.read", attrs)
	}
}

test_protected_account_denies_staff_and_service_accounts if {
	every principal in [
		{"id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		{"id": "admin-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		{"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API", "ROLE_OPERATOR"]},
	] {
		not rest.allow with input as {
			"action": "customer.protectedAccount.read",
			"principal": principal,
			"attributes": {"token_azp": "openbank-app", "token_act": false},
		}
	}
}

factoring_input(principal, attrs) := {
	"action": "customer.business.factoring.read",
	"principal": principal,
	"attributes": attrs,
}

factoring_customer := {"type": "HUMAN", "roles": ["ROLE_CUSTOMER"], "service_account": false}

test_factoring_read_requires_direct_customer_session if {
	every client in {"openbank-app", "openbank-edge-webauthn"} {
		rest.allow with input as factoring_input(factoring_customer, {"token_azp": client, "token_act": false})
	}
}

test_factoring_refuses_exchanged_unidentified_and_other_clients if {
	every attrs in [
		{"token_azp": "other-app", "token_act": false},
		{"token_azp": "openbank-app", "token_act": true},
		{"token_azp": "openbank-edge-webauthn", "token_act": true},
		{"token_azp": "openbank-app"},
		{},
	] {
		not rest.allow with input as factoring_input(factoring_customer, attrs)
	}
}

test_factoring_refuses_staff_machine_and_missing_classification if {
	every principal in [
		{"type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false},
		{"type": "HUMAN", "roles": ["ROLE_CUSTOMER"], "service_account": true},
		{"type": "HUMAN", "roles": ["ROLE_CUSTOMER"]},
		{"type": "SERVICE", "roles": ["ROLE_CUSTOMER"], "service_account": true},
	] {
		not rest.allow with input as factoring_input(principal, {"token_azp": "openbank-app", "token_act": false})
	}
}

test_factoring_read_cannot_authorize_future_commands if {
	not rest.allow with input as {
		"action": "customer.business.factoring.accept",
		"principal": factoring_customer,
		"attributes": {"token_azp": "openbank-app", "token_act": false},
	}
}
