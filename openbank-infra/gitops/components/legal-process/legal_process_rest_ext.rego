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
