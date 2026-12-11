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

case_read_actions := {"legal.case.browse", "legal.case.inspect", "legal.case.timeline.inspect"}
case_write_actions := {"legal.case.create", "legal.case.assign", "legal.case.instrument.revise"}
legal_machine := object.union(machine, {"roles": ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"]})

test_legal_staff_roles_can_read_cases if {
	every role in ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"] {
		every action in case_read_actions {
			allow with input as {"principal": object.union(human, {"roles": [role]}), "action": action}
		}
	}
}

test_only_officers_and_supervisors_can_write_cases if {
	every role in ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"] {
		every action in case_write_actions {
			allow with input as {"principal": object.union(human, {"roles": [role]}), "action": action}
		}
	}
}

test_counsel_cannot_write_cases if {
	every action in case_write_actions {
		not allow with input as {"principal": object.union(human, {"roles": ["ROLE_LEGAL_COUNSEL"]}), "action": action}
	}
}

test_person_without_legal_role_cannot_touch_cases if {
	every action in case_read_actions | case_write_actions {
		not allow with input as {"principal": human, "action": action}
	}
}

test_machine_cannot_write_cases_even_with_legal_roles if {
	every action in case_write_actions {
		not allow with input as {"principal": legal_machine, "action": action}
	}
}

test_machine_cannot_read_cases_even_with_legal_roles if {
	every action in case_read_actions {
		not allow with input as {"principal": legal_machine, "action": action}
	}
}
