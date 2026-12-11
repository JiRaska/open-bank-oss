# SPDX-License-Identifier: Apache-2.0
# Court-notice evidence: account M2M verification is separate from a person's legal attestation.
package openbank.rest

import rego.v1

allowed_reasons contains "account-court-notice-verification" if {
	machine_named("service-account-openbank-account")
	"ROLE_API" in input.principal.roles
	input.action == "legal.court-notice.verify"
}

allowed_reasons contains "human-court-notice-attestation" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_LEGAL_INTAKE" in input.principal.roles
	input.action == "legal.inbox.court-notice.attest"
}

prohibited if {
	principal_is_machine
	input.action == "legal.inbox.court-notice.attest"
}

legal_case_read_actions := {"legal.case.browse", "legal.case.inspect", "legal.case.timeline.inspect"}
legal_case_write_actions := {"legal.case.create", "legal.case.assign", "legal.case.instrument.revise"}
legal_case_read_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}
legal_case_write_roles := {"ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"}

allowed_reasons contains "legal-case-read" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	input.action in legal_case_read_actions
	some role in legal_case_read_roles
	role in input.principal.roles
}

allowed_reasons contains "human-legal-case-write" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	input.action in legal_case_write_actions
	some role in legal_case_write_roles
	role in input.principal.roles
}

prohibited if {
	principal_is_machine
	input.action in legal_case_write_actions
}
