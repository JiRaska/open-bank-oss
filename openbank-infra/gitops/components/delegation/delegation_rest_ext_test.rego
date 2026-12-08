# SPDX-License-Identifier: Apache-2.0
# Unit tests for delegation_rest_ext.rego (ADR-0232).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego, and `opa test <dir>`
# would try to load it as data and die with a merge error):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/delegation/delegation_rest_ext.rego \
#            openbank-infra/gitops/components/delegation/delegation_rest_ext_test.rego
#
# Do NOT add another service's *_rest_ext.rego to the same invocation: they all extend the
# same package and would cross-contaminate allowed_reasons (issue #1797 follow-up 2).

package openbank.rest

import rego.v1

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}

viewer := {"service_account": false, "type": "HUMAN", "id": "u-view", "roles": ["ROLE_VIEWER"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}

# The shared backend identity: classified HUMAN and carrying ROLE_OPERATOR in the realm. This is
# the principal the whole file is shaped around — a role-only write rule would hand it the power
# to mint payment rights over any customer's account.
services_m2m := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

# --- staff: bank-side lifecycle ---

test_operator_may_suspend if {
	"operator-delegation-write" in allowed_reasons with input as {"principal": operator, "action": "delegation.suspend"}
}

test_admin_may_reinstate if {
	"operator-delegation-write" in allowed_reasons with input as {"principal": admin, "action": "delegation.reinstate"}
}

test_viewer_may_not_suspend if {
	count(allowed_reasons) == 0 with input as {"principal": viewer, "action": "delegation.suspend"}
}

# --- durable lifecycle approval inbox ---

test_operator_may_read_lifecycle_approval if {
	"operator-delegation-approval" in allowed_reasons with input as {
		"principal": operator,
		"action": "delegation.approval.read",
	}
}

test_operator_may_propose_lifecycle_approval if {
	"operator-delegation-approval" in allowed_reasons with input as {
		"principal": operator,
		"action": "delegation.approval.propose",
	}
}

test_admin_may_decide_lifecycle_approval if {
	"operator-delegation-approval" in allowed_reasons with input as {
		"principal": admin,
		"action": "delegation.approval.decide",
	}
}

test_viewer_may_not_read_lifecycle_approval if {
	count(allowed_reasons) == 0 with input as {
		"principal": viewer,
		"action": "delegation.approval.read",
	}
}

test_shared_backend_is_prohibited_from_lifecycle_approvals if {
	prohibited with input as {
		"principal": services_m2m,
		"action": "delegation.approval.read",
	}
}

test_edge_is_prohibited_from_lifecycle_approval_mutations if {
	prohibited with input as {
		"principal": edge,
		"action": "delegation.approval.propose",
	}
}

# --- the regression this file exists to prevent ---

test_shared_backend_identity_may_not_offer if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.offer"}
}

test_shared_backend_identity_may_not_revoke if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.revoke"}
}

test_shared_backend_identity_may_not_suspend if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.suspend"}
}

# --- customer path via the edge ---

test_edge_may_offer if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.offer"}
}

test_edge_may_preview if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.preview"}
}

test_shared_backend_identity_may_not_preview if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.preview"}
}

test_edge_may_revoke if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.revoke"}
}

test_edge_may_read_its_customer_recertifications if {
	"edge-service-delegation" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.recertification.read",
	}
}

test_edge_may_confirm_its_customer_recertifications if {
	"edge-service-delegation" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.recertification.confirm",
	}
}

test_shared_backend_identity_may_not_confirm_recertifications if {
	count(allowed_reasons) == 0 with input as {
		"principal": services_m2m,
		"action": "delegation.recertification.confirm",
	}
}

test_edge_may_manage_its_customer_approval_groups if {
	"edge-service-delegation" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.approval-group.manage",
	}
}

test_shared_backend_may_not_manage_approval_groups if {
	count(allowed_reasons) == 0 with input as {
		"principal": services_m2m,
		"action": "delegation.approval-group.manage",
	}
}

# ADR-0249 D3 — the spend-reservation trio. Enumerated one by one rather than in a loop so a
# failure names WHICH action regressed: they are three separate lines in the rule, and a partial
# edit is the likely mistake.
test_edge_may_reserve if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.reserve"}
}

test_edge_may_confirm_reservation if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.reserve.confirm"}
}

test_edge_may_release_reservation if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.reserve.release"}
}

test_edge_may_verify_external_disclosure if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.disclosure.verify"}
}

test_edge_may_release_external_disclosure if {
	"edge-service-delegation" in allowed_reasons with input as {"principal": edge, "action": "delegation.disclosure.release"}
}

test_shared_backend_identity_may_not_release_external_disclosure if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.disclosure.release"}
}

# The reservation actions must not become reachable by the shared backend identity: it holds
# ROLE_OPERATOR in at least one realm, and `matrix-allows` in base rest.rego turns any
# role_action_matrix entry into a permit for a HUMAN principal holding that role. This asserts the
# edge widening above did not leak sideways.
test_services_m2m_may_not_reserve if {
	count(allowed_reasons) == 0 with input as {"principal": services_m2m, "action": "delegation.reserve"}
}

# suspend/reinstate are bank acts; the edge exposes no route for them and must not be able to
# reach them even if one were added by mistake.
test_edge_may_not_suspend if {
	count(allowed_reasons) == 0 with input as {"principal": edge, "action": "delegation.suspend"}
}

test_edge_may_not_reinstate if {
	count(allowed_reasons) == 0 with input as {"principal": edge, "action": "delegation.reinstate"}
}

# --- the one action open to a plain backend caller ---

test_backend_service_may_check if {
	"service-delegation-check" in allowed_reasons with input as {
		"principal": services_m2m,
		"action": "delegation.check",
	}
}

test_check_is_not_open_to_an_anonymous_caller if {
	count(allowed_reasons) == 0 with input as {
		"principal": {"service_account": false, "type": "ANONYMOUS", "id": "anonymous", "roles": []},
		"action": "delegation.check",
	}
}

# Known-positive that rest.rego is actually loaded alongside this file: every negative assertion
# above is `count(allowed_reasons) == 0`, which would pass vacuously if the base policy were
# missing from the invocation. operator-read-any is a BASE rule, so this test fails loudly if it
# is.
test_base_policy_is_loaded if {
	"operator-read-any" in allowed_reasons with input as {"principal": operator, "action": "delegation.read"}
}

# Assert the final composed decision: a different allow reason must not admit customer confirmation.
test_only_edge_may_confirm_recertification if {
    every principal in [operator, admin, viewer, services_m2m, {"type": "HUMAN", "roles": ["ROLE_ADMIN"]}] {
        allow == false with input as {"principal": principal, "action": "delegation.recertification.confirm"}
    }
}

test_edge_confirmation_final_decision_allows if {
    allow.allow == true with input as {"principal": edge, "action": "delegation.recertification.confirm"}
}

# --- ADR-0312 business signing: the edge only ---

test_edge_may_sign_business_approval if {
	"edge-service-business-signing" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.signing.approval.sign",
	}
}

test_edge_may_claim_business_release if {
	"edge-service-business-signing" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.signing.approval.claim",
	}
}

test_edge_may_read_pending_for_human if {
	"edge-service-business-signing" in allowed_reasons with input as {
		"principal": edge,
		"action": "delegation.signing.pending.read",
	}
}

test_edge_is_not_prohibited_from_signing if {
	not prohibited with input as {"principal": edge, "action": "delegation.signing.approval.sign"}
}

test_shared_backend_is_prohibited_from_business_signing if {
	prohibited with input as {"principal": services_m2m, "action": "delegation.signing.approval.claim"}
}

test_shared_backend_cannot_read_signing_policy if {
	prohibited with input as {"principal": services_m2m, "action": "delegation.signing.policy.read"}
}

test_operator_gets_no_write_reason_for_signing if {
	not "operator-delegation-write" in allowed_reasons with input as {
		"principal": operator,
		"action": "delegation.signing.approval.sign",
	}
}

test_operator_is_prohibited_from_business_signing if {
	prohibited with input as {"principal": operator, "action": "delegation.signing.approval.sign"}
}

test_statutory_delegation_admits_the_named_edge_for_each_action if {
    every action in ["issue", "accept", "read", "sign", "close"] {
        allow with input as {"principal": edge, "action": concat("", ["delegation.statutory.", action])}
    }
}

test_statutory_delegation_denies_human_operator_and_shared_machine if {
    every caller in [
        {"type": "HUMAN", "id": "synthetic-staff", "roles": ["ROLE_OPERATOR", "ROLE_API"]},
        {"type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR", "ROLE_API"], "service_account": true},
    ] {
        not allow with input as {"principal": caller, "action": "delegation.statutory.read"}
        not allow with input as {"principal": caller, "action": "delegation.statutory.sign"}
    }
}

# --- ADR-0383 D6 customer MCP payment proposals ---

mcp := {"service_account": true, "client_id": "openbank-mcp", "type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}

proposal_decisions := {
	"delegation.proposal.read",
	"delegation.proposal.approve",
	"delegation.proposal.reject",
	"delegation.proposal.execution",
}

test_mcp_may_create_a_proposal if {
	allow with input as {"principal": mcp, "action": "delegation.proposal.create"}
}

test_hosted_proposal_status_requires_verified_mcp_service if {
	action := "delegation.proposal.hosted-status"
	allow with input as {"principal": mcp, "action": action}
	every principal in [edge, operator, admin, services_m2m, markerless_mcp] {
		not allow with input as {"principal": principal, "action": action}
		prohibited with input as {"principal": principal, "action": action}
	}
}

test_mcp_may_not_read_approve_reject_or_record_execution if {
	every action in proposal_decisions {
		not allow with input as {"principal": mcp, "action": action}
	}
}

test_edge_may_read_and_decide_its_customer_proposals if {
	every action in proposal_decisions {
		allow with input as {"principal": edge, "action": action}
	}
}

test_edge_may_not_create_a_proposal if {
	not allow with input as {"principal": edge, "action": "delegation.proposal.create"}
}

test_staff_and_shared_backend_may_not_touch_proposals if {
	every principal in [operator, admin, services_m2m] {
		every action in proposal_decisions | {"delegation.proposal.create"} {
			not allow with input as {"principal": principal, "action": action}
		}
	}
}

# --- ADR-0383 D3: mcp-service resolving a customer's MCP_CLIENT grants ---

mcp_m2m := {"service_account": true, "client_id": "openbank-mcp", "type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}

resolve := {"action": "delegation.mcp-client.resolve"}

test_mcp_service_may_resolve_mcp_client_grants if {
	allow with input as object.union(resolve, {"principal": mcp_m2m})
}

test_shared_backend_identity_may_not_resolve_mcp_client_grants if {
	not allow with input as object.union(resolve, {"principal": services_m2m})
}

test_edge_may_not_resolve_mcp_client_grants if {
	not allow with input as object.union(resolve, {"principal": edge})
}

test_staff_operator_may_not_resolve_mcp_client_grants if {
	not allow with input as object.union(resolve, {"principal": operator})
}

# A machine wearing mcp-service's principal name on another client's token borrows nothing.
test_renamed_machine_may_not_resolve_mcp_client_grants if {
	not allow with input as object.union(resolve, {"principal": object.union(mcp_m2m, {"client_id": "openbank-services"})})
}

record_activity := {"action": "delegation.mcp-client.activity.record"}

test_mcp_service_may_record_connection_activity if {
	"mcp-connection-activity-record" in allowed_reasons with input as object.union(record_activity, {"principal": mcp_m2m})
	allow with input as object.union(record_activity, {"principal": mcp_m2m})
}

test_other_callers_may_not_record_connection_activity if {
	not allow with input as object.union(record_activity, {"principal": services_m2m})
	not allow with input as object.union(record_activity, {"principal": edge})
	not allow with input as object.union(record_activity, {"principal": operator})
	not allow with input as object.union(record_activity, {"principal": {"type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}})
}

# machine_named's legacy branch admits a marker-less principal by name; this grant must not.
test_mcp_name_without_service_account_marker_may_not_resolve if {
	not allow with input as object.union(resolve, {"principal": {"type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}})
}

# --- proposal-create grant pinned to the service-account marker (defence in depth) ---

markerless_mcp := {"type": "HUMAN", "id": "service-account-openbank-mcp", "roles": ["ROLE_API"]}

test_genuine_mcp_service_account_may_create_proposal_pinned if {
	allow with input as {"principal": mcp_m2m, "action": "delegation.proposal.create"}
}

test_mcp_name_without_marker_may_not_create_proposal if {
	not allow with input as {"principal": markerless_mcp, "action": "delegation.proposal.create"}
	prohibited with input as {"principal": markerless_mcp, "action": "delegation.proposal.create"}
}

test_human_named_mcp_with_service_account_false_may_not_create_proposal if {
	p := object.union(mcp_m2m, {"service_account": false})
	not allow with input as {"principal": p, "action": "delegation.proposal.create"}
	prohibited with input as {"principal": p, "action": "delegation.proposal.create"}
}

authorize_balance_read := {"action": "delegation.mcp-client.authorize-balance-read"}

mcp_read_issuer := {
	"type": "HUMAN", "service_account": true, "client_id": "openbank-mcp-read-issuer",
	"id": "service-account-openbank-mcp-read-issuer", "roles": ["ROLE_API"],
}

mcp_balance_reader := {
	"type": "HUMAN", "service_account": true, "client_id": "openbank-balance-mcp-reader",
	"id": "service-account-openbank-balance-mcp-reader", "roles": ["ROLE_API"],
}

test_dedicated_mcp_read_issuer_may_request_balance_permit if {
	allow with input as object.union(authorize_balance_read, {"principal": mcp_read_issuer})
}

test_dedicated_mcp_read_issuer_is_vetoed_on_ordinary_delegation_reads if {
	prohibited with input as {"principal": mcp_read_issuer, "action": "delegation.read"}
}

test_mcp_lookup_identity_may_not_request_balance_permit if {
	principal := {
		"type": "HUMAN", "service_account": true, "client_id": "openbank-mcp",
		"id": "service-account-openbank-mcp", "roles": ["ROLE_API"],
	}
	prohibited with input as object.union(authorize_balance_read, {"principal": principal})
}

check_balance_grant := {"action": "delegation.mcp-client.check-balance-grant"}

test_balance_reader_can_check_grant if {
	allow with input as object.union(check_balance_grant, {"principal": mcp_balance_reader})
}

test_balance_reader_is_vetoed_on_ordinary_delegation_reads if {
	prohibited with input as {"principal": mcp_balance_reader, "action": "delegation.read"}
}

test_mcp_read_identities_cannot_use_either_others_action if {
	not allow with input as object.union(check_balance_grant, {"principal": mcp_read_issuer})
	not allow with input as object.union(authorize_balance_read, {"principal": mcp_balance_reader})
}

test_shared_service_cannot_check_balance_grant if {
	prohibited with input as object.union(check_balance_grant, {"principal": services_m2m})
}

test_mcp_connect_customer_actions_require_verified_edge if {
    edge := {
        "id": "service-account-openbank-edge",
        "type": "HUMAN",
        "client_id": "openbank-edge",
        "service_account": true,
        "roles": ["ROLE_API"],
    }
    every action in {"delegation.mcp-connect.customer.read", "delegation.mcp-connect.customer.select"} {
        "mcp-connect-customer-edge" in allowed_reasons with input as {"action": action, "principal": edge}
        prohibited with input as {"action": action, "principal": object.remove(edge, {"service_account"})}
    }
}

test_mcp_mandate_customer_actions_require_verified_edge if {
    edge := {
        "id": "service-account-openbank-edge",
        "type": "HUMAN",
        "client_id": "openbank-edge",
        "service_account": true,
        "roles": ["ROLE_API"],
    }
    every action in {"delegation.mcp-mandate.customer.read", "delegation.mcp-mandate.customer.write"} {
        "mcp-connect-customer-edge" in allowed_reasons with input as {"action": action, "principal": edge}
        prohibited with input as {"action": action, "principal": object.remove(edge, {"service_account"})}
        not allow with input as {"action": action, "principal": object.union(edge, {"id": "service-account-openbank-mcp"})}
    }
}

test_mcp_connect_issuer_actions_require_keycloak_machine if {
    issuer := {
        "id": "service-account-openbank-keycloak-mcp",
        "type": "HUMAN",
        "client_id": "openbank-keycloak-mcp",
        "service_account": true,
        "roles": ["ROLE_API"],
    }
    every action in {"stage", "activate", "family-status", "rotate-hosted-refresh"} {
        operation := sprintf("delegation.mcp-connect.issuer.%s", [action])
        "mcp-connect-issuer" in allowed_reasons with input as {"action": operation, "principal": issuer}
        prohibited with input as {"action": operation, "principal": object.remove(issuer, {"service_account"})}
    }
}

test_native_handoff_roles_are_issuer_and_edge_scoped if {
    issuer := {
        "id": "service-account-openbank-keycloak-mcp",
        "type": "HUMAN",
        "client_id": "openbank-keycloak-mcp",
        "service_account": true,
        "roles": ["ROLE_API"],
    }
    edge := {
        "id": "service-account-openbank-edge",
        "type": "HUMAN",
        "client_id": "openbank-edge",
        "service_account": true,
        "roles": ["ROLE_OPERATOR"],
    }
    every action in {"native-issue", "native-claimed-party", "native-attest-selection", "native-consume"} {
        operation := sprintf("delegation.mcp-connect.issuer.%s", [action])
        "mcp-native-handoff-issuer" in allowed_reasons with input as {"action": operation, "principal": issuer}
        prohibited with input as {"action": operation, "principal": edge}
        prohibited with input as {"action": operation, "principal": object.remove(issuer, {"service_account"})}
        prohibited with input as {"action": operation, "principal": object.union(issuer, {"roles": ["ROLE_OPERATOR"]})}
    }
    every action in {"native-claim", "native-selected-binding", "native-mark-verified"} {
        operation := sprintf("delegation.mcp-connect.customer.%s", [action])
        "mcp-native-handoff-edge" in allowed_reasons with input as {"action": operation, "principal": edge}
        prohibited with input as {"action": operation, "principal": issuer}
        prohibited with input as {"action": operation, "principal": object.remove(edge, {"service_account"})}
        prohibited with input as {"action": operation, "principal": object.union(edge, {"roles": ["ROLE_API"]})}
    }
}

# --- ADR-0384 D4 MCP channel operator surface ---

test_operator_may_suspend_mcp_client if {
	"operator-mcp-channel" in allowed_reasons with input as {"principal": operator, "action": "delegation.mcpClientSuspend"}
}

test_admin_may_decide_mcp_client_action if {
	"operator-mcp-channel" in allowed_reasons with input as {"principal": admin, "action": "delegation.mcpClientAction.decide"}
}

test_mcp_operator_actions_never_ride_the_broad_write_rule if {
	not "operator-delegation-write" in allowed_reasons with input as {"principal": operator, "action": "delegation.mcpClientBulkRevoke"}
}

test_viewer_may_not_use_mcp_kill_switch if {
	count(allowed_reasons) == 0 with input as {"principal": viewer, "action": "delegation.mcpClientSuspend"}
}

test_shared_backend_is_prohibited_from_mcp_operator_actions if {
	every action in mcp_operator_actions {
		prohibited with input as {"principal": services_m2m, "action": action}
	}
}

test_edge_is_prohibited_from_mcp_operator_revoke if {
	prohibited with input as {"principal": edge, "action": "delegation.operatorRevoke"}
}
