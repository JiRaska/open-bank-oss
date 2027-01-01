# SPDX-License-Identifier: Apache-2.0
package openbank.rest_test

import data.openbank.rest
import rego.v1

human(id, role) := {"type": "HUMAN", "id": id, "roles": [role], "service_account": false}

test_operator_may_make_and_viewer_may_read if {
	rest.allow with input as {"principal": human("maker", "ROLE_OPERATOR"), "action": "factoring.submit"}
	rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.aging"}
}

test_checker_may_approve_and_operator_may_not if {
	rest.allow with input as {"principal": human("checker", "ROLE_CREDIT_RISK"), "action": "factoring.approve"}
	not rest.allow with input as {"principal": human("maker", "ROLE_OPERATOR"), "action": "factoring.approve"}
}

test_viewer_and_checker_cannot_write_as_maker if {
	not rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.fund"}
	not rest.allow with input as {"principal": human("checker", "ROLE_CREDIT_RISK"), "action": "factoring.submit"}
}

test_receipt_read_grant_does_not_allow_cash_write if {
	rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.receiptRead"}
	not rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.receiveCash"}
}

test_accounting_retry_is_operator_only if {
	rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": "factoring.retryAccounting"}
	rest.allow with input as {"principal": human("admin", "ROLE_ADMIN"), "action": "factoring.retryAccounting"}
	not rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.retryAccounting"}
	not rest.allow with input as {"principal": human("checker", "ROLE_CREDIT_RISK"), "action": "factoring.retryAccounting"}
	machine := {"type": "HUMAN", "id": "service-account-openbank-factoring", "roles": ["ROLE_OPERATOR"], "service_account": true}
	not rest.allow with input as {"principal": machine, "action": "factoring.retryAccounting"}
}

test_machine_and_missing_flag_denied if {
	machine := {"type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR", "ROLE_ADMIN"], "service_account": true}
	not rest.allow with input as {"principal": machine, "action": "factoring.fund"}
	missing_flag := {"type": "HUMAN", "id": "lookalike", "roles": ["ROLE_OPERATOR"]}
	not rest.allow with input as {"principal": missing_flag, "action": "factoring.submit"}
}

console_lists := {"factoring.overview", "factoring.receivableList", "factoring.accountingList", "factoring.facilityList", "factoring.debtorLimitList", "factoring.receiptList"}

test_every_staff_role_reads_the_console_lists if {
	every role in {"ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN", "ROLE_VIEWER"} {
		every action in console_lists {
			rest.allow with input as {"principal": human("staff", role), "action": action}
		}
	}
}

test_machine_and_customer_do_not_read_the_console_lists if {
	machine := {"type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"], "service_account": true}
	every action in console_lists {
		not rest.allow with input as {"principal": machine, "action": action}
		not rest.allow with input as {"principal": human("customer", "ROLE_CUSTOMER"), "action": action}
	}
}

test_limit_change_has_separate_authorities if {
	rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": "factoring.proposeDebtorLimit"}
	rest.allow with input as {"principal": human("risk", "ROLE_CREDIT_RISK"), "action": "factoring.decideDebtorLimit"}
	not rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": "factoring.decideDebtorLimit"}
	not rest.allow with input as {"principal": human("risk", "ROLE_CREDIT_RISK"), "action": "factoring.proposeDebtorLimit"}
	not rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": "factoring.setDebtorLimit"}
	every action in {"factoring.getDebtorLimitReview", "factoring.listDebtorLimitReviews"} {
		rest.allow with input as {"principal": human("risk", "ROLE_CREDIT_RISK"), "action": action}
		not rest.allow with input as {"principal": human("reader", "ROLE_VIEWER"), "action": action}
	}
}

test_company_requires_both_staff_scopes if {
	rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": "factoring.company"}
	rest.allow with input as {"principal": human("viewer", "ROLE_VIEWER"), "action": "factoring.company"}
	not rest.allow with input as {"principal": human("risk", "ROLE_CREDIT_RISK"), "action": "factoring.company"}
	not rest.allow with input as {"principal": human("kyc", "ROLE_KYC"), "action": "factoring.company"}
	machine := {"type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_ADMIN"], "service_account": true}
	every action in {"factoring.company", "factoring.proposeDebtorLimit", "factoring.decideDebtorLimit"} {
		not rest.allow with input as {"principal": machine, "action": action}
	}
}

test_funding_hold_applies_even_with_other_grants if {
	every role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_CREDIT_RISK", "ROLE_VIEWER"} {
		input_data := {"principal": human("maker", role), "action": "factoring.fund"}
		rest.prohibited with input as input_data
		not rest.allow with input as input_data
	}
}

test_funding_hold_preserves_cash_application_and_recovery if {
	every action in {"factoring.receiveCash", "factoring.allocate", "factoring.retryAccounting", "factoring.accountingList"} {
		rest.allow with input as {"principal": human("operator", "ROLE_OPERATOR"), "action": action}
	}
}

edge := {"type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"], "service_account": true, "client_id": "openbank-edge"}

test_edge_reads_only_customer_receivables if {
	rest.allowed_reasons == {"factoring-customer-read"} with input as {"principal": edge, "action": "factoring.customerReceivables"}
	rest.allow with input as {"principal": edge, "action": "factoring.customerReceivables"}
	every action in {"factoring.receivableList", "factoring.receivable", "factoring.company", "factoring.submit", "factoring.fund"} {
		not rest.allow with input as {"principal": edge, "action": action}
	}
}

test_no_other_identity_reads_customer_receivables if {
	callers := [
		object.union(edge, {"id": "service-account-openbank-services"}),
		object.union(edge, {"client_id": "openbank-services"}),
		object.union(edge, {"service_account": false}),
		object.remove(edge, ["service_account"]),
		object.remove(edge, ["client_id"]),
		human("customer", "ROLE_CUSTOMER"),
		human("operator", "ROLE_OPERATOR"),
	]
	every caller in callers {
		not rest.allow with input as {"principal": caller, "action": "factoring.customerReceivables"}
	}
}
