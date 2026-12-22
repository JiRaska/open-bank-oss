# SPDX-License-Identifier: Apache-2.0
package openbank.operational_resilience_test

import data.openbank.rest
import rego.v1

grants := {}
base := {
	"principal": {"id": "sub-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_COMPLIANCE"], "attributes": {"person_id": "person-1"}},
	"resource": {"type": "operationalResilienceEntity", "id": "entity-1"},
	"attributes": {"strong_auth": true, "entity_grant_valid": true},
	"action": "operationalResilienceRegime.activate",
}

test_scoped_human_activate if {
	decision := rest.allow with input as base with data.operational_resilience as grants
	decision.allow
}

test_ungranted_entity_denied if {
	denied := object.union(base, {"attributes": {"strong_auth": true, "entity_grant_valid": false}})
	not rest.allow with input as denied with data.operational_resilience as grants
}

test_missing_grants_denied if {
	denied := object.union(object.remove(base, {"attributes"}), {"attributes": {"strong_auth": true}})
	not rest.allow with input as denied with data.operational_resilience as {}
}

test_machine_denied_even_with_role if {
	machine := object.union(base.principal, {"service_account": true})
	not rest.allow with input as object.union(base, {"principal": machine}) with data.operational_resilience as grants
}

test_weak_auth_denied if {
	denied := object.union(base, {"attributes": {"strong_auth": false}})
	not rest.allow with input as denied with data.operational_resilience as grants
}

test_unprivileged_grantee_denied if {
	principal := object.union(base.principal, {"roles": ["ROLE_ADMIN"]})
	denied := object.union(base, {"principal": principal})
	not rest.allow with input as denied with data.operational_resilience as grants
}

test_unknown_action_denied if {
	denied := object.union(base, {"action": "operationalResilienceRegime.delete"})
	not rest.allow with input as denied with data.operational_resilience as grants
}

test_grant_admin_requires_verified_human_and_strong_auth if {
	principal := object.union(base.principal, {"roles": ["ROLE_ADMIN"]})
	request := object.union(base, {"principal": principal, "action": "operationalResilienceGrant.approve"})
	decision := rest.allow with input as request
	decision.allow
	no_mfa := object.union(request, {"attributes": {"strong_auth": false}})
	not rest.allow with input as no_mfa
	machine := object.union(principal, {"service_account": true})
	not rest.allow with input as object.union(request, {"principal": machine})
}

test_bia_approve_requires_scope_and_strong_auth if {
	request := object.union(base, {"action": "operationalResilienceBia.approve"})
	decision := rest.allow with input as request
	decision.allow
	no_scope := object.union(request, {"attributes": {"entity_grant_valid": false}})
	not rest.allow with input as no_scope
	no_mfa := object.union(request, {"attributes": {"strong_auth": false}})
	not rest.allow with input as no_mfa
}

test_bia_unknown_action_denied if {
	request := object.union(base, {"action": "operationalResilienceBia.delete"})
	not rest.allow with input as request
}

test_third_party_roles_scope_and_mfa if {
	some action in {"approve", "activate", "terminate"}
	request := object.union(base, {"action": concat("", ["operationalResilienceThirdParty.", action])})
	decision := rest.allow with input as request
	decision.allow
	no_scope := object.union(request, {"attributes": {"entity_grant_valid": false, "strong_auth": true}})
	not rest.allow with input as no_scope
	no_mfa := object.union(request, {"attributes": {"entity_grant_valid": true, "strong_auth": false}})
	not rest.allow with input as no_mfa
}

test_third_party_rejects_machine_unknown_action_and_unprivileged_role if {
	request := object.union(base, {"action": "operationalResilienceThirdParty.read"})
	principal := object.union(base.principal, {"service_account": true})
	not rest.allow with input as object.union(request, {"principal": principal})
	unknown := object.union(request, {"action": "operationalResilienceThirdParty.delete"})
	not rest.allow with input as unknown
	admin := object.union(base.principal, {"roles": ["ROLE_ADMIN"]})
	not rest.allow with input as object.union(request, {"principal": admin})
}

test_bia_graph_approval_requires_scope_and_strong_auth if {
	request := object.union(base, {"action": "operationalResilienceBiaGraph.approve"})
	decision := rest.allow with input as request
	decision.allow
	no_scope := object.union(request, {"attributes": {"entity_grant_valid": false, "strong_auth": true}})
	not rest.allow with input as no_scope
	no_mfa := object.union(request, {"attributes": {"entity_grant_valid": true, "strong_auth": false}})
	not rest.allow with input as no_mfa
}

test_bia_graph_authoring_and_read_scope if {
	every action in {"read", "create", "update", "submit"} {
		request := object.union(base, {"action": concat("", ["operationalResilienceBiaGraph.", action]), "attributes": {"entity_grant_valid": true, "strong_auth": false}})
		decision := rest.allow with input as request
		decision.allow
		no_scope := object.union(request, {"attributes": {"entity_grant_valid": false}})
		not rest.allow with input as no_scope
	}
}
