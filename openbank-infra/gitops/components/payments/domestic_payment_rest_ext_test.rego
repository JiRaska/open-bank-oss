# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
#
# opa-test-data: real
#
# Unit tests for the scoped-initiator rule of domestic_payment_rest_ext.rego (#15016), against the
# declared scoped_payment_initiators that the bundle mounts. The principals carry ROLE_API alone,
# as the realm grants it, so no role-based reason can admit them.

package openbank.rest_test

import rego.v1

import data.openbank.rest

reason := "service-scoped-payment-initiator"

actions := {
	"domestic-payment.create",
	"domestic-payment.createDelegated",
	"domestic-payment.read",
	"domestic-payment.list",
	"domestic-payment.transitionStatus",
	"domestic-payment.confirmation.read",
}

declared := {
	"openbank-psd2": {"domestic-payment.create", "domestic-payment.read"},
	"openbank-pension": {"domestic-payment.create"},
}

machine(client) := {
	"service_account": true,
	"client_id": client,
	"type": "HUMAN",
	"id": sprintf("service-account-%v", [client]),
	"roles": ["ROLE_API"],
}

ask(principal, action) := {"principal": principal, "action": action}

test_declared_initiators_are_admitted_to_their_actions_for_this_reason if {
	every client, granted in declared {
		every action in granted {
			rest.allow with input as ask(machine(client), action)
			reason in rest.allowed_reasons with input as ask(machine(client), action)
		}
	}
}

test_declared_initiators_are_refused_every_other_action if {
	every client, granted in declared {
		every action in actions - granted {
			not rest.allow with input as ask(machine(client), action)
		}
	}
}

test_an_undeclared_machine_is_refused if {
	every action in actions {
		not rest.allow with input as ask(machine("openbank-billing"), action)
	}
}

# The name alone is not the identity: the verified client must match it.
test_the_name_with_another_client_is_refused if {
	every client, granted in declared {
		lookalike := object.union(machine(client), {"client_id": "openbank-billing"})
		every action in granted {
			not rest.allow with input as ask(lookalike, action)
		}
	}
}

test_the_name_without_the_verified_client_or_marker_is_refused if {
	every client, granted in declared {
		unnamed := object.remove(machine(client), {"client_id"})
		unmarked := object.remove(machine(client), {"service_account", "client_id"})
		every action in granted {
			not rest.allow with input as ask(unnamed, action)
			not reason in rest.allowed_reasons with input as ask(unmarked, action)
		}
	}
}

test_a_person_with_the_name_is_refused if {
	person := object.union(machine("openbank-psd2"), {"service_account": false})
	not rest.allow with input as ask(person, "domestic-payment.create")
}
