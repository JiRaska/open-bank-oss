# SPDX-License-Identifier: Apache-2.0
# Synthetic bank actors only. Outside all deployed policy directories.
package openbank.rest

import rego.v1

assignment_verified_staff if {
    input.principal.type == "HUMAN"
    input.principal.service_account == false
    not principal_is_machine
    is_string(input.principal.id)
    trim_space(input.principal.id) == input.principal.id
    input.principal.id != ""
    not startswith(lower(input.principal.id), "service-account-")
}

allowed_reasons contains "assignment-desk" if {
    assignment_verified_staff
    input.action == "factoring.proposeAssignment"
    "ROLE_OPERATOR" in input.principal.roles
}

allowed_reasons contains "assignment-second-review" if {
    assignment_verified_staff
    input.action == "factoring.decideAssignment"
    "ROLE_CREDIT_RISK" in input.principal.roles
}
