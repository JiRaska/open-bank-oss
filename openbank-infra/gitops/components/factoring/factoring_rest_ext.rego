# SPDX-License-Identifier: Apache-2.0
package openbank.rest

import rego.v1

factoring_reads := {"factoring.receivable", "factoring.receivableEvents", "factoring.receiptRead", "factoring.availability", "factoring.aging", "factoring.dilution", "factoring.overview", "factoring.receivableList", "factoring.accountingList", "factoring.facilityList", "factoring.debtorLimitList", "factoring.receiptList"}
factoring_maker_writes := {"factoring.createFacility", "factoring.proposeDebtorLimit", "factoring.submit", "factoring.verify", "factoring.fund", "factoring.creditNote", "factoring.recourse", "factoring.receiveCash", "factoring.allocate", "factoring.propose"}
factoring_checker_writes := {"factoring.approve", "factoring.decideDebtorLimit"}
factoring_recovery_writes := {"factoring.retryAccounting"}

allowed_reasons contains "factoring-staff-read" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN", "ROLE_VIEWER"}
	role in input.principal.roles
	input.action in factoring_reads
}

allowed_reasons contains "factoring-maker" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action in factoring_maker_writes
}

allowed_reasons contains "factoring-accounting-recovery" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action in factoring_recovery_writes
}

allowed_reasons contains "factoring-checker" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_CREDIT_RISK", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action in factoring_checker_writes
}

allowed_reasons contains "factoring-limit-review" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN"}
    role in input.principal.roles
    input.action in {"factoring.listDebtorLimitReviews", "factoring.getDebtorLimitReview"}
}

allowed_reasons contains "factoring-company" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_VIEWER"}
    role in input.principal.roles
    input.action == "factoring.company"
}

# The edge reads one verified seller's own invoices. The service also checks its grant and KYB.
allowed_reasons contains "factoring-customer-read" if {
	input.action == "factoring.customerReceivables"
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	input.principal.client_id == "openbank-edge"
	machine_named("service-account-openbank-edge")
}

# Temporary sandbox hold (#20341). Veto every grant path, including inherited admin roles.
# Keep collection, accounting recovery and existing workflows available.
prohibited if input.action == "factoring.fund"
