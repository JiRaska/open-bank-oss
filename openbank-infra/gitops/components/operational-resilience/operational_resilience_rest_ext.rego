# SPDX-License-Identifier: Apache-2.0
package openbank.rest

import rego.v1

resilience_action if startswith(input.action, "operationalResilienceRegime.")

resilience_person_id := object.get(object.get(input.principal, "attributes", {}), "person_id", "")
resilience_entity_id := object.get(object.get(input, "resource", {}), "id", "")
resilience_grants := object.get(data.operational_resilience, "entity_grants", {})

resilience_scoped if {
	object.get(object.get(input, "resource", {}), "type", "") == "operationalResilienceEntity"
	resilience_person_id != ""
	resilience_entity_id != ""
	resilience_entity_id in object.get(resilience_grants, resilience_person_id, [])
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
