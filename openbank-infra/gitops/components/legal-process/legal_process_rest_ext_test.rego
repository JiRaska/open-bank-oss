# SPDX-License-Identifier: Apache-2.0
package openbank.rest

import rego.v1

machine := {"type": "HUMAN", "id": "service-account-openbank-account", "service_account": true, "client_id": "openbank-account", "roles": ["ROLE_API", "ROLE_LEGAL_INTAKE"]}

human := {"type": "HUMAN", "id": "legal-intake-person", "service_account": false, "roles": ["ROLE_API", "ROLE_LEGAL_INTAKE"]}

test_named_account_can_verify if {
	allow with input as {"principal": machine, "action": "legal.court-notice.verify"}
}

test_other_machine_cannot_verify if {
	not allow with input as {"principal": object.union(machine, {"id": "service-account-openbank-services"}), "action": "legal.court-notice.verify"}
}

test_person_cannot_use_machine_verification if {
	not allow with input as {"principal": human, "action": "legal.court-notice.verify"}
}

test_person_can_attest if {
	allow with input as {"principal": human, "action": "legal.inbox.court-notice.attest"}
}

test_machine_cannot_attest_even_with_intake_role if {
	not allow with input as {"principal": machine, "action": "legal.inbox.court-notice.attest"}
}
