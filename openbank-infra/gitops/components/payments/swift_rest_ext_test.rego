# SPDX-License-Identifier: Apache-2.0
# Unit tests for swift_rest_ext.rego (ADR-0034 Phase 5, #266, #15724).
#
# Run from repo root:
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/payments/swift_rest_ext.rego \
#            openbank-infra/gitops/components/payments/swift_rest_ext_test.rego \
#            openbank-libs/governance/rules-opa-data.yaml

package openbank.rest_test

import data.openbank.rest
import rego.v1

person(roles) := {"service_account": false, "type": "HUMAN", "id": "u-1", "roles": roles}

machine(name, roles) := {
	"service_account": true,
	"client_id": sprintf("openbank-%v", [name]),
	"type": "HUMAN",
	"id": sprintf("service-account-openbank-%v", [name]),
	"roles": roles,
}

resolution_writes := {"swift.dispatch-resolution.propose", "swift.dispatch-resolution.decide"}

reason := "operator-swift-dispatch-resolution-write"

test_staff_may_resolve_a_held_message if {
	every role in ["ROLE_OPERATOR", "ROLE_ADMIN"] {
		every action in resolution_writes {
			reason in rest.allowed_reasons with input as {"principal": person([role]), "action": action}
			decision := rest.allow with input as {"principal": person([role]), "action": action}
			decision.allow == true
		}
	}
}

test_staff_without_the_role_may_not_resolve if {
	every role in ["ROLE_VIEWER", "ROLE_PAYMENTS", "ROLE_COMPLIANCE", "ROLE_API", "ROLE_CUSTOMER"] {
		every action in resolution_writes {
			not rest.allow.allow with input as {"principal": person([role]), "action": action}
		}
	}
}

# Service accounts arrive typed HUMAN and one of them holds ROLE_OPERATOR.
test_no_machine_may_resolve if {
	every name in ["services", "edge", "swift", "mcp"] {
		every action in resolution_writes {
			not rest.allow.allow with input as {"principal": machine(name, ["ROLE_OPERATOR", "ROLE_API"]), "action": action}
		}
	}
}

test_no_agent_may_resolve if {
	every action in resolution_writes {
		not rest.allow.allow with input as {
			"principal": {"service_account": false, "type": "AI_AGENT", "id": "agent:ops", "roles": ["ROLE_OPERATOR"]},
			"action": action,
		}
	}
}

test_staff_may_read_the_history if {
	decision := rest.allow with input as {"principal": person(["ROLE_OPERATOR"]), "action": "swift.dispatch-resolution.read"}
	decision.allow == true
}

test_the_message_lifecycle_grant_is_unchanged if {
	every verb in ["send", "acknowledge", "reject"] {
		"operator-swift-write" in rest.allowed_reasons with input as {
			"principal": person(["ROLE_OPERATOR"]),
			"action": sprintf("swift.%s", [verb]),
		}
	}
}
