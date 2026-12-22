# SPDX-License-Identifier: Apache-2.0
package openbank.rest

import rego.v1

resilience_action if startswith(input.action, "operationalResilienceRegime.")

resilience_person_id := object.get(object.get(input.principal, "attributes", {}), "person_id", "")
resilience_entity_id := object.get(object.get(input, "resource", {}), "id", "")

resilience_scoped if {
	object.get(object.get(input, "resource", {}), "type", "") == "operationalResilienceEntity"
	resilience_person_id != ""
	resilience_entity_id != ""
	object.get(input.attributes, "entity_grant_valid", false) == true
}

prohibited if {
	resilience_action
	not resilience_scoped
}

prohibited if {
	resilience_action
	input.principal.type != "HUMAN"
}

prohibited if {
	resilience_action
	principal_is_machine
}

prohibited if {
	input.action in {"operationalResilienceRegime.approve", "operationalResilienceRegime.activate"}
	object.get(input.attributes, "strong_auth", false) != true
}

allowed_reasons contains "operational-resilience-scoped-review" if {
	resilience_action
	input.action in {"operationalResilienceRegime.read", "operationalResilienceRegime.evaluate", "operationalResilienceRegime.propose"}
	resilience_scoped
	input.principal.type == "HUMAN"
	not principal_is_machine
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) > 0
}

allowed_reasons contains "operational-resilience-scoped-approval" if {
	input.action in {"operationalResilienceRegime.publish", "operationalResilienceRegime.approve", "operationalResilienceRegime.activate"}
	resilience_scoped
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_COMPLIANCE" in input.principal.roles
}

prohibited if {
	input.action in {"operationalResilienceRegime.publish", "operationalResilienceRegime.approve", "operationalResilienceRegime.activate"}
	not "ROLE_COMPLIANCE" in input.principal.roles
}

prohibited if {
	input.action in {"operationalResilienceRegime.read", "operationalResilienceRegime.evaluate", "operationalResilienceRegime.propose"}
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) == 0
}

prohibited if {
	resilience_action
	not input.action in {
		"operationalResilienceRegime.publish",
		"operationalResilienceRegime.propose",
		"operationalResilienceRegime.approve",
		"operationalResilienceRegime.activate",
		"operationalResilienceRegime.read",
		"operationalResilienceRegime.evaluate",
	}
}

grant_admin_action if startswith(input.action, "operationalResilienceGrant.")

prohibited if {
	grant_admin_action
	not input.action in {"operationalResilienceGrant.propose", "operationalResilienceGrant.approve", "operationalResilienceGrant.revoke"}
}

prohibited if {
	grant_admin_action
	input.principal.type != "HUMAN"
}

prohibited if {
	grant_admin_action
	principal_is_machine
}

prohibited if {
	grant_admin_action
	not "ROLE_ADMIN" in input.principal.roles
}

prohibited if {
	grant_admin_action
	object.get(input.attributes, "strong_auth", false) != true
}

prohibited if {
	grant_admin_action
	object.get(object.get(input.principal, "attributes", {}), "person_id", "") == ""
}

allowed_reasons contains "operational-resilience-grant-admin" if {
	grant_admin_action
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_ADMIN" in input.principal.roles
	object.get(input.attributes, "strong_auth", false) == true
}

bia_action if startswith(input.action, "operationalResilienceBia.")
bia_action if startswith(input.action, "operationalResilienceBiaGraph.")

prohibited if {
	bia_action
	not input.action in {"operationalResilienceBia.read", "operationalResilienceBia.create", "operationalResilienceBia.submit", "operationalResilienceBia.approve", "operationalResilienceBiaGraph.read", "operationalResilienceBiaGraph.create", "operationalResilienceBiaGraph.update", "operationalResilienceBiaGraph.submit", "operationalResilienceBiaGraph.approve"}
}

prohibited if {
	bia_action
	not resilience_scoped
}

prohibited if {
	bia_action
	input.principal.type != "HUMAN"
}

prohibited if {
	bia_action
	principal_is_machine
}

prohibited if {
	bia_action
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) == 0
}

prohibited if {
	input.action in {"operationalResilienceBia.approve", "operationalResilienceBiaGraph.approve"}
	object.get(input.attributes, "strong_auth", false) != true
}

allowed_reasons contains "operational-resilience-scoped-bia" if {
	bia_action
	resilience_scoped
	input.principal.type == "HUMAN"
	not principal_is_machine
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) > 0
}

third_party_action if startswith(input.action, "operationalResilienceThirdParty.")

prohibited if {
	third_party_action
	not input.action in {"operationalResilienceThirdParty.read", "operationalResilienceThirdParty.create", "operationalResilienceThirdParty.submit", "operationalResilienceThirdParty.approve", "operationalResilienceThirdParty.activate", "operationalResilienceThirdParty.terminate"}
}

prohibited if {
	third_party_action
	not resilience_scoped
}

prohibited if {
	third_party_action
	input.principal.type != "HUMAN"
}

prohibited if {
	third_party_action
	principal_is_machine
}

prohibited if {
	third_party_action
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) == 0
}

prohibited if {
	input.action in {"operationalResilienceThirdParty.approve", "operationalResilienceThirdParty.activate", "operationalResilienceThirdParty.terminate"}
	object.get(input.attributes, "strong_auth", false) != true
}

allowed_reasons contains "operational-resilience-scoped-third-party" if {
	third_party_action
	resilience_scoped
	input.principal.type == "HUMAN"
	not principal_is_machine
	count({role | role := input.principal.roles[_]; role in {"ROLE_COMPLIANCE", "ROLE_RISK"}}) > 0
}
