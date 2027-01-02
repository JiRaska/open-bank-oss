# SPDX-License-Identifier: Apache-2.0
package openbank.rest_test

import data.openbank.rest
import rego.v1

assignment_principal(identity, role) := {"type":"HUMAN","id":identity,"roles":[role],"service_account":false}

test_bank_assignments_have_different_roles if {
    maker := assignment_principal("requesting-officer", "ROLE_OPERATOR")
    checker := assignment_principal("checking-officer", "ROLE_CREDIT_RISK")
    rest.allow with input as {"principal": maker, "action": "factoring.proposeAssignment"}
    not rest.allow with input as {"principal": maker, "action": "factoring.decideAssignment"}
    rest.allow with input as {"principal": checker, "action": "factoring.decideAssignment"}
    not rest.allow with input as {"principal": checker, "action": "factoring.proposeAssignment"}
}

test_bank_assignment_product_actions_refuse_client_and_machine_identities if {
    every action in {"factoring.proposeAssignment", "factoring.decideAssignment"} {
        every actor in {
            assignment_principal("reader", "ROLE_VIEWER"),
            assignment_principal("admin", "ROLE_ADMIN"),
            assignment_principal("business", "ROLE_CUSTOMER"),
            assignment_principal("service-account-payments", "ROLE_CREDIT_RISK"),
            assignment_principal("", "ROLE_CREDIT_RISK"),
            assignment_principal("Service-Account-alternate", "ROLE_OPERATOR"),
            assignment_principal(" checker ", "ROLE_CREDIT_RISK"),
            object.remove(assignment_principal("missing", "ROLE_OPERATOR"), {"service_account"}),
            object.union(assignment_principal("agent", "ROLE_CREDIT_RISK"), {"type":"AI_AGENT"}),
            object.union(assignment_principal("service", "ROLE_OPERATOR"), {"service_account":true}),
        } {
            not rest.allow with input as {"principal": actor, "action": action}
        }
    }
}

test_staff_signature_grant_never_licenses_the_mobile_actor_to_approve_their_own_case if {
    actor := "synthetic-signer"
    not rest.allow with input as {"principal": assignment_principal(actor, "ROLE_CUSTOMER"), "action":"factoring.decideAssignment"}
    not rest.allow with input as {"principal": assignment_principal(actor, "ROLE_CREDIT_RISK"), "action":"factoring.delegateFunding"}
}
