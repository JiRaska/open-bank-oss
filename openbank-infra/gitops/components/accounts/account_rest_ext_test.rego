# SPDX-License-Identifier: Apache-2.0
# Unit tests for account_rest_ext.rego (2026-08-05, #3734).
# opa-test-data: real
#
# Run EXPLICITLY by file:
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/accounts/account_rest_ext.rego \
#            openbank-infra/gitops/components/accounts/account_rest_ext_test.rego

package openbank.rest_test

import rego.v1

import data.openbank.rest

operator := {"service_account": false, "type": "HUMAN", "id": "u-op", "roles": ["ROLE_OPERATOR"]}

admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}

edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

shared := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]}

# The bundle's role_action_matrix grants ROLE_OPERATOR ALL ten account.* actions — this is what
# matrix-allows re-admits to both M2M clients without the exclusion + veto pair. Shape mirrors
# data.rules.authz.role_action_matrix[role].grant[_] (rules-opa-data.yaml).
rules_mock := {"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
	"account.approval.decide",
	"account.authorize",
	"account.close",
	"account.create",
	"account.freeze",
	"account.list",
	"account.read",
	"account.search",
	"account.unfreeze",
	"account.update",
]}}}}

# --- humans: unchanged ---

test_operator_closes_account if {
	rest.allow with input as {"principal": operator, "action": "account.close"}
		with data.rules as rules_mock
}

test_admin_freezes_account if {
	rest.allow with input as {"principal": admin, "action": "account.freeze"}
		with data.rules as rules_mock
}

# --- edge: verified customer self-service preserved via the identity rule ---

test_edge_may_create_via_identity_rule if {
	rest.allow with input as {"principal": edge, "action": "account.create"}
		with data.rules as rules_mock
}

test_edge_may_update_via_identity_rule if {
	rest.allow with input as {"principal": edge, "action": "account.update"}
		with data.rules as rules_mock
}

# --- edge: sensitive lifecycle + four-eyes decisions closed on BOTH paths ---

test_edge_denied_close if {
	not rest.allow with input as {"principal": edge, "action": "account.close"}
		with data.rules as rules_mock
}

test_edge_denied_freeze if {
	not rest.allow with input as {"principal": edge, "action": "account.freeze"}
		with data.rules as rules_mock
}

test_edge_denied_unfreeze if {
	not rest.allow with input as {"principal": edge, "action": "account.unfreeze"}
		with data.rules as rules_mock
}

test_edge_denied_authorize if {
	not rest.allow with input as {"principal": edge, "action": "account.authorize"}
		with data.rules as rules_mock
}

test_edge_denied_approval_decide if {
	not rest.allow with input as {"principal": edge, "action": "account.approval.decide"}
		with data.rules as rules_mock
}

test_edge_veto_fires_on_close if {
	rest.prohibited with input as {"principal": edge, "action": "account.close"}
		with data.rules as rules_mock
}

test_edge_no_operator_rule_on_close if {
	not "operator-account-write" in rest.allowed_reasons
		with input as {"principal": edge, "action": "account.close"}
		with data.rules as rules_mock
}

# --- shared client: read-only identity grant preserved, no operator write path ---

test_shared_may_read_via_identity_rule if {
	rest.allow with input as {"principal": shared, "action": "account.read"}
		with data.rules as rules_mock
}

test_shared_no_operator_rule_on_update if {
	not "operator-account-write" in rest.allowed_reasons
		with input as {"principal": shared, "action": "account.update"}
		with data.rules as rules_mock
}

# --- #10486 batch 5: per-service read identities (ROLE_API only, exactly as the realm grants) ---

sa_api(name) := {"service_account": true, "client_id": sprintf("openbank-%v", [name]), "type": "HUMAN", "id": sprintf("service-account-openbank-%v", [name]), "roles": ["ROLE_API"]}

b5_rules := {
	"authz": {"role_action_matrix": {"ROLE_OPERATOR": {"grant": [
		"account.approval.decide", "account.authorize", "account.close", "account.create",
		"account.freeze", "account.list", "account.read", "account.search", "account.unfreeze",
		"account.update",
	]}}},
	"money_path_services": [],
	"money_path_action_prefixes": {},
	"four_eyes": {"verbs": [], "actions": []},
	"feature_flags": {"prohibited_flag_combinations": [], "money_path_flags": []},
	"shared_m2m_write_prohibition": {"reasons": []},
}

b5_grants := {
	"analytics-sink": {"reason": "service-analytics-sink-account-read", "actions": {"account.list"}},
	"billing": {"reason": "service-billing-account-read", "actions": {"account.list", "account.read"}},
	"interest": {"reason": "service-interest-account-read", "actions": {"account.list", "account.read"}},
	"document": {"reason": "service-document-account-read", "actions": {"account.list"}},
	"lending": {"reason": "service-lending-account-read", "actions": {"account.list"}},
	"party": {"reason": "service-party-account-read", "actions": {"account.list"}},
	"psd2": {"reason": "service-psd2-account-read", "actions": {"account.read"}},
	"swift": {"reason": "service-swift-account-read", "actions": {"account.read"}},
	"tax-reporting": {"reason": "service-tax-reporting-account-read", "actions": {"account.list"}},
}

b5_all_account_actions := {
	"account.approval.decide", "account.authorize", "account.close", "account.create",
	"account.freeze", "account.list", "account.read", "account.search", "account.unfreeze",
	"account.update",
}

test_b5_each_identity_may_perform_its_granted_reads if {
	every name, g in b5_grants {
		every action in g.actions {
			d := rest.allow with input as {"principal": sa_api(name), "action": action}
				with data.rules as b5_rules
			d.allow == true
			g.reason in rest.allowed_reasons with input as {"principal": sa_api(name), "action": action}
				with data.rules as b5_rules
		}
	}
}

test_b5_each_identity_denied_everything_else if {
	every name, g in b5_grants {
		every action in b5_all_account_actions - g.actions {
			rest.allow == false with input as {"principal": sa_api(name), "action": action}
				with data.rules as b5_rules
		}
	}
}

# Another service account holding ROLE_API (mcp-service's future identity) and the shared client
# once it holds ROLE_API only: both must be denied every account read. Remove a principal.id line
# from a batch-5 rule and widen it to a prefix, and this goes red.
test_other_role_api_sa_denied_account_reads if {
	every p in [sa_api("mcp"), sa_api("kyb")] {
		every action in {"account.list", "account.read"} {
			rest.allow == false with input as {"principal": p, "action": action}
				with data.rules as b5_rules
		}
	}
}

# The shared client keeps its pre-existing account.read identity rule (service-backend-account-m2m)
# but loses account.list with ROLE_OPERATOR: that is the edge batch 5 moves off it.
test_shared_role_api_only_denied_account_list if {
	rest.allow == false with input as {"principal": sa_api("services"), "action": "account.list"}
		with data.rules as b5_rules
}

# --- ADR-0335 D2: pension-service gets the ownership projection and nothing else ---

pension := {"type": "HUMAN", "service_account": true, "client_id": "openbank-pension", "id": "service-account-openbank-pension", "roles": ["ROLE_API"]}

billing_sa := {"type": "HUMAN", "id": "service-account-openbank-billing", "roles": ["ROLE_API"]}

pension_as_agent := {"type": "AI_AGENT", "id": "service-account-openbank-pension", "roles": ["ROLE_API"]}

verify_input(principal) := {
	"principal": principal,
	"action": "account.verifyOwnership",
	"resource": {"type": "account", "id": "00000000-0000-0000-0000-0000000000aa"},
}

test_pension_may_verify_ownership if {
	rest.allow with input as verify_input(pension) with data.rules as rules_mock
	"service-account-verify-ownership" in rest.allowed_reasons with input as verify_input(pension)
		with data.rules as rules_mock
}

test_pension_may_not_read_or_list_accounts if {
	every action in {
		"account.read", "account.list", "account.search", "account.create", "account.update",
		"account.close", "account.freeze", "account.unfreeze", "account.authorize",
	} {
		not rest.allow with input as {"principal": pension, "action": action, "resource": {"type": "account", "id": "a-1"}}
			with data.rules as rules_mock
	}
}

test_other_machines_may_not_verify_ownership if {
	every principal in [shared, edge, billing_sa, pension_as_agent] {
		not rest.allow with input as verify_input(principal) with data.rules as rules_mock
	}
}

test_operator_may_verify_ownership if {
	rest.allow with input as verify_input(operator) with data.rules as rules_mock
}

sdd_sa := {"type": "HUMAN", "service_account": true, "client_id": "openbank-sdd", "id": "service-account-openbank-sdd", "roles": ["ROLE_API"]}

test_sdd_may_verify_ownership_and_nothing_else if {
	rest.allow with input as verify_input(sdd_sa) with data.rules as rules_mock
	not rest.allow with input as {"principal": sdd_sa, "action": "account.read", "resource": {"type": "account", "id": "a-1"}}
		with data.rules as rules_mock
}

# Current PEP marker must be explicit true with the matching client. Absent is the
# deliberate legacy ABI; explicit null is malformed and must not borrow that path.
tax_reporting_guard_identity := {"type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]}

test_tax_reporting_current_and_absent_legacy_allowed if {
	every principal in [tax_reporting_guard_identity, object.union(tax_reporting_guard_identity, {"service_account": true, "client_id": "openbank-tax-reporting"})] {
		rest.allow.allow with input as {"principal": principal, "action": "account.list"}
	}
}

test_tax_reporting_explicit_null_marker_denied if {
	not rest.allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, {"service_account": null, "client_id": "openbank-tax-reporting"}), "action": "account.list"}
}

test_tax_reporting_false_or_bad_client_binding_denied if {
	every changed in [
		{"service_account": false, "client_id": "openbank-tax-reporting"},
		{"service_account": true, "client_id": "another-client"},
		{"service_account": true},
		{"service_account": true, "client_id": "openbank-tax-reporting", "id": "service-account-another-client"},
	] {
		not rest.allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, changed), "action": "account.list"}
	}
}

# #8481 / ADR-0341 — interest-service's own principal reads the published catalog (catalog.read)
# and nothing else; the shared openbank-services principal and other ROLE_API holders stay denied.
interest_catalog := {"type": "HUMAN", "service_account": true, "client_id": "openbank-interest", "id": "service-account-openbank-interest", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}

test_interest_catalog_read_allowed if {
	rest.allow.allow with input as {"principal": interest_catalog, "action": "catalog.read", "resource": {"type": "catalog", "id": "r-1"}}
		with data.rules as rules_mock
}

test_interest_catalog_read_needs_scope_role if {
	not rest.allow.allow with input as {"principal": object.union(interest_catalog, {"roles": ["ROLE_API"]}), "action": "catalog.read", "resource": {"type": "catalog", "id": "r-1"}}
		with data.rules as rules_mock
}

test_interest_catalog_grant_is_read_only if {
	every action in ["catalog.author", "catalog.publish", "catalog.pensionApproval.decide"] {
		not rest.allow.allow with input as {"principal": interest_catalog, "action": action, "resource": {"type": "catalog", "id": "r-1"}}
			with data.rules as rules_mock
	}
}

test_shared_and_other_api_principals_denied_catalog_read if {
	every principal in [
		object.union(shared, {"roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}),
		{"type": "HUMAN", "service_account": true, "client_id": "openbank-billing", "id": "service-account-openbank-billing", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]},
		object.union(interest_catalog, {"client_id": "another-client"}),
	] {
		not rest.allow.allow with input as {"principal": principal, "action": "catalog.read", "resource": {"type": "catalog", "id": "r-1"}}
			with data.rules as rules_mock
	}
}

test_tax_reporting_can_read_gsft_roster if {
	principal := object.union(tax_reporting_guard_identity, {"service_account": true, "client_id": "openbank-tax-reporting"})
	rest.allow.allow with input as {"principal": principal, "action": "account.gsft.roster"}
}

test_other_service_cannot_read_gsft_roster if {
	principal := object.union(tax_reporting_guard_identity, {"service_account": true, "client_id": "another-client"})
	not rest.allow.allow with input as {"principal": principal, "action": "account.gsft.roster"}
}

# --- protected account (o.s.ř. §304c): legal duty split, operators and machines denied ---

legal_officer := {"service_account": false, "type": "HUMAN", "id": "u-lo", "roles": ["ROLE_LEGAL_OFFICER"]}

legal_approver := {"service_account": false, "type": "HUMAN", "id": "u-la", "roles": ["ROLE_LEGAL_APPROVER"]}

legal_machine := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_LEGAL_APPROVER", "ROLE_OPERATOR"]}

test_protected_officer_proposes_but_cannot_establish if {
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.propose", "resource": "r"}
	not rest.allow with input as {"principal": legal_officer, "action": "account.protected.establish", "resource": "r"}
}

test_protected_approver_establishes_but_cannot_propose if {
	rest.allow with input as {"principal": legal_approver, "action": "account.protected.establish", "resource": "r"}
	not rest.allow with input as {"principal": legal_approver, "action": "account.protected.propose", "resource": "r"}
}

test_protected_operator_and_admin_denied_writes if {
	not rest.allow with input as {"principal": operator, "action": "account.protected.establish", "resource": "r"}
	not rest.allow with input as {"principal": admin, "action": "account.protected.propose", "resource": "r"}
	not rest.allow with input as {"principal": operator, "action": "account.protected.propose", "resource": "r"}
	not rest.allow with input as {"principal": operator, "action": "account.protected.withdrawDecide", "resource": "r"}
		with data.rules as rules_mock
}

test_protected_machine_denied_even_with_legal_role if {
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.establish", "resource": "r"}
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.read", "resource": "r"}
}

legal_intake := {"service_account": false, "type": "HUMAN", "id": "u-li", "roles": ["ROLE_LEGAL_INTAKE"]}

test_protected_notice_recorded_by_intake_never_officer if {
	rest.allow with input as {"principal": legal_intake, "action": "account.protected.notice", "resource": "r"}
	not rest.allow with input as {"principal": legal_officer, "action": "account.protected.notice", "resource": "r"}
	not rest.allow with input as {"principal": legal_intake, "action": "account.protected.propose", "resource": "r"}
}

test_protected_withdraw_by_officer_not_approver if {
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.withdraw", "resource": "r"}
	not rest.allow with input as {"principal": legal_approver, "action": "account.protected.withdraw", "resource": "r"}
		with data.rules as rules_mock
}

# Front-line staff serve the debtor who asked for the account: read, file, record the client's
# withdrawal. Never record the court notice (evidence), never decide. Explicit grants, not operator-read-any.
supervisor := {"service_account": false, "type": "HUMAN", "id": "u-sup", "roles": ["ROLE_SUPERVISOR"]}

viewer := {"service_account": false, "type": "HUMAN", "id": "u-view", "roles": ["ROLE_VIEWER"]}

# These read the real generated governance data: account.protected.read must be withheld from
# operator-read-any (rules.yaml: authz.operator_read_any_excluded_actions), so front-line access
# comes from the explicit grant and admin stays denied (ADR-0397 D5).

frontline_actions := {"account.protected.read", "account.protected.request", "account.protected.withdraw"}

decision_actions := {"account.protected.notice", "account.protected.propose", "account.protected.establish", "account.protected.withdrawDecide"}

test_protected_frontline_files_and_reads if {
	every p in [operator, supervisor] {
		every a in frontline_actions {
			rest.allow with input as {"principal": p, "action": a, "resource": "r"}
		}
	}
}

test_protected_frontline_never_decides if {
	every p in [operator, supervisor] {
		every a in decision_actions {
			not rest.allow with input as {"principal": p, "action": a, "resource": "r"}
		}
	}
}

test_protected_admin_viewer_machine_denied_frontline_actions if {
	every p in [admin, viewer, legal_machine, shared] {
		every a in frontline_actions {
			not rest.allow with input as {"principal": p, "action": a, "resource": "r"}
		}
	}
}

test_protected_withdrawal_decided_by_approver_only if {
	rest.allow with input as {"principal": legal_approver, "action": "account.protected.withdrawDecide", "resource": "r"}
	not rest.allow with input as {"principal": legal_officer, "action": "account.protected.withdrawDecide", "resource": "r"}
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.withdrawDecide", "resource": "r"}
}

test_transaction_reads_booking_context if {
	rest.allow with input as {"principal": {"service_account": true, "type": "HUMAN", "id": "service-account-openbank-transaction", "client_id": "openbank-transaction", "roles": ["ROLE_API"]}, "action": "account.read"}
		with data.rules as rules_mock
}

test_transaction_cannot_mutate_account if {
	not rest.allow with input as {"principal": {"service_account": true, "type": "HUMAN", "id": "service-account-openbank-transaction", "client_id": "openbank-transaction", "roles": ["ROLE_API"]}, "action": "account.update"}
		with data.rules as rules_mock
}

# --- protection status + client-document hand-over (front-line, ADR-0397 D5) ---

supervisor := {"service_account": false, "type": "HUMAN", "id": "u-sup", "roles": ["ROLE_SUPERVISOR"]}

viewer := {"service_account": false, "type": "HUMAN", "id": "u-view", "roles": ["ROLE_VIEWER"]}

test_protected_status_granted_to_frontline_legal_compliance_audit if {
	every role in [
		"ROLE_OPERATOR", "ROLE_SUPERVISOR", "ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER",
		"ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_COMPLIANCE", "ROLE_AUDITOR",
	] {
		rest.allow with input as {"principal": {"service_account": false, "type": "HUMAN", "id": "u", "roles": [role]}, "action": "account.protected.status", "resource": "r"}
	}
}

test_protected_status_denied_admin_viewer_machine if {
	not rest.allow with input as {"principal": admin, "action": "account.protected.status", "resource": "r"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": viewer, "action": "account.protected.status", "resource": "r"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.status", "resource": "r"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": shared, "action": "account.protected.status", "resource": "r"}
		with data.rules as rules_mock
}

test_protected_client_document_frontline_and_intake_only if {
	rest.allow with input as {"principal": operator, "action": "account.protected.client-document", "resource": "r"}
	rest.allow with input as {"principal": supervisor, "action": "account.protected.client-document", "resource": "r"}
	rest.allow with input as {"principal": legal_intake, "action": "account.protected.client-document", "resource": "r"}
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.client-document", "resource": "r"}
	not rest.allow with input as {"principal": legal_approver, "action": "account.protected.client-document", "resource": "r"}
	not rest.allow with input as {"principal": admin, "action": "account.protected.client-document", "resource": "r"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": viewer, "action": "account.protected.client-document", "resource": "r"}
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.client-document", "resource": "r"}
}

test_protected_client_document_grant_does_not_open_court_notice if {
	not rest.allow with input as {"principal": operator, "action": "account.protected.notice", "resource": "r"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": supervisor, "action": "account.protected.notice", "resource": "r"}
		with data.rules as rules_mock
}

# --- party protection status: staff as account.protected.status, plus customer-edge only ---

edge_sa := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}

test_party_status_allows_customer_edge_sa if {
	rest.allow with input as {"principal": edge_sa, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
}

party_sa := {"service_account": true, "client_id": "openbank-party", "type": "HUMAN", "id": "service-account-openbank-party", "roles": ["ROLE_API"]}

test_party_status_allows_party_service_sa if {
	rest.allow with input as {"principal": party_sa, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
}

test_party_status_staff_same_as_account_status if {
	rest.allow with input as {"principal": operator, "action": "account.protected.partyStatus", "resource": "p"}
	rest.allow with input as {"principal": legal_approver, "action": "account.protected.partyStatus", "resource": "p"}
	not rest.allow with input as {"principal": admin, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": viewer, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
}

test_party_status_denies_other_machines if {
	not rest.allow with input as {"principal": shared, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": sa_api("billing"), "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock

	# neither a renamed client nor a person named like the edge can borrow the grant
	not rest.allow with input as {"principal": object.union(edge_sa, {"client_id": "openbank-other"}), "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": object.union(edge_sa, {"service_account": false}), "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": object.union(party_sa, {"client_id": "openbank-other"}), "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": object.union(party_sa, {"service_account": false}), "action": "account.protected.partyStatus", "resource": "p"}
		with data.rules as rules_mock
}

# Enumerated from the policy's own grant table, so an action added later is covered here too.
test_permitted_machines_reach_nothing_else_protected if {
	actions := object.keys(rest.protected_account_grants) - {"account.protected.partyStatus"}
	count(actions) > 10
	every action in actions | {"account.protected.partyStatus.x", "account.protected.unlisted"} {
		every role_set in [["ROLE_API"], ["ROLE_API", "ROLE_OPERATOR", "ROLE_LEGAL_COUNSEL"]] {
			every sa in [edge_sa, party_sa] {
				not rest.allow with input as {"principal": object.union(sa, {"roles": role_set}), "action": action, "resource": "r"}
					with data.rules as rules_mock
			}
		}
	}
}

# --- protected account: work list and §304c(4) re-designation ---

legal_intake_rd := {"service_account": false, "type": "HUMAN", "id": "u-li", "roles": ["ROLE_LEGAL_INTAKE"]}

auditor_rd := {"service_account": false, "type": "HUMAN", "id": "u-au", "roles": ["ROLE_AUDITOR"]}

test_protected_list_for_read_roles_only if {
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.queue"}
	rest.allow with input as {"principal": auditor_rd, "action": "account.protected.queue"}
	not rest.allow with input as {"principal": operator, "action": "account.protected.queue"}
	not rest.allow with input as {"principal": admin, "action": "account.protected.queue"}
}

test_protected_list_machine_vetoed if {
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.queue"}
}

test_redesignation_call_by_officer_only if {
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.redesignationRequest", "resource": "r"}
	not rest.allow with input as {"principal": legal_intake_rd, "action": "account.protected.redesignationRequest", "resource": "r"}
	not rest.allow with input as {"principal": legal_approver, "action": "account.protected.redesignationRequest", "resource": "r"}
	not rest.allow with input as {"principal": operator, "action": "account.protected.redesignationRequest", "resource": "r"}
}

test_designation_recorded_by_intake_or_officer if {
	rest.allow with input as {"principal": legal_intake_rd, "action": "account.protected.redesignate", "resource": "r"}
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.redesignate", "resource": "r"}
	not rest.allow with input as {"principal": legal_approver, "action": "account.protected.redesignate", "resource": "r"}
	not rest.allow with input as {"principal": admin, "action": "account.protected.redesignate", "resource": "r"}
}

test_designation_decided_by_approver_human_only if {
	rest.allow with input as {"principal": legal_approver, "action": "account.protected.redesignationDecide", "resource": "r"}
	not rest.allow with input as {"principal": legal_officer, "action": "account.protected.redesignationDecide", "resource": "r"}
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.redesignationDecide", "resource": "r"}
	not rest.allow with input as {"principal": legal_machine, "action": "account.protected.redesignate", "resource": "r"}
	not rest.allow with input as {"principal": operator, "action": "account.protected.redesignationDecide", "resource": "r"}
}

# The protected-account read discloses who holds a court-designated account outside enforcement.
# Base operator-read-any admits ROLE_OPERATOR/ROLE_ADMIN to every `*.read` unless the action is in
# rules.yaml authz.operator_read_any_excluded_actions. This suite's opa-test-data directive mounts
# the REAL generated governance data at data.rules, so dropping the exclusion reddens the admin
# denial below. Operators are deliberately allowed by the explicit front-line grant tested above.

test_protected_read_denied_to_admin if {
	not rest.allow with input as {"principal": admin, "action": "account.protected.read", "resource": "r"}
}

test_protected_read_allowed_to_legal_roles if {
	rest.allow with input as {"principal": legal_intake, "action": "account.protected.read", "resource": "r"}
	rest.allow with input as {"principal": legal_officer, "action": "account.protected.read", "resource": "r"}
}

# --- ADR-0406 slice 2: an ADMIN under a JIT elevation verified against legal-process ---------
elev_rules_mock := {"admin_elevation": {
	"elevatable_roles": ["ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"],
	"read_actions": ["account.protected.read", "account.protected.queue"],
	"write_actions": ["account.protected.establish", "account.protected.propose"],
	"excluded_actions": ["legal.court-notification.unmatched.read"],
}}

elev_now := time.now_ns() / 1000000000

elevated_admin(role) := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN", role]}

elev_attrs(role, access, expires_at) := {
	"admin_elevation_id": "e-1",
	"admin_elevation_expires_at": expires_at,
	"admin_elevation_access": access,
	"admin_elevation_roles": [role],
}

elev_input(principal, action, attrs) := {"principal": principal, "action": action, "resource": {"type": "account", "id": "r1"}, "attributes": attrs}

test_plain_admin_cannot_establish_protected_account if {
	not rest.allow.allow with input as elev_input(admin, "account.protected.establish", {})
		with data.rules as elev_rules_mock
}

test_live_write_elevation_establishes_protected_account if {
	rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_APPROVER"), "account.protected.establish",
		elev_attrs("ROLE_LEGAL_APPROVER", "WRITE", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

test_read_elevation_reads_queue_but_cannot_establish if {
	rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_OFFICER"), "account.protected.queue",
		elev_attrs("ROLE_LEGAL_OFFICER", "READ", elev_now + 600),
	)
		with data.rules as elev_rules_mock
	not rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_APPROVER"), "account.protected.establish",
		elev_attrs("ROLE_LEGAL_APPROVER", "READ", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

test_expired_elevation_cannot_establish if {
	not rest.allow.allow with input as elev_input(
		elevated_admin("ROLE_LEGAL_APPROVER"), "account.protected.establish",
		elev_attrs("ROLE_LEGAL_APPROVER", "WRITE", elev_now - 1),
	)
		with data.rules as elev_rules_mock
}

test_machine_with_elevation_attributes_cannot_act_on_protected_accounts if {
	machine := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_ADMIN", "ROLE_LEGAL_APPROVER"]}
	not rest.allow.allow with input as elev_input(
		machine, "account.protected.establish",
		elev_attrs("ROLE_LEGAL_APPROVER", "WRITE", elev_now + 600),
	)
		with data.rules as elev_rules_mock
}

# A READ elevation neither removes the admin's ordinary reads nor lets any write through.
test_read_elevation_keeps_ordinary_reads_and_denies_writes if {
	person := elevated_admin("ROLE_LEGAL_OFFICER")
	every action in ["account.read", "account.list", "account.search"] {
		rest.allow.allow with input as elev_input({"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN"]}, action, {})
			with data.rules as elev_rules_mock
		every access in ["READ", "WRITE"] {
			rest.allow.allow with input as elev_input(person, action, elev_attrs("ROLE_LEGAL_OFFICER", access, elev_now + 600))
				with data.rules as elev_rules_mock
		}
	}
	every action in ["account.close", "account.freeze", "account.update", "account.protected.propose"] {
		not rest.allow.allow with input as elev_input(person, action, elev_attrs("ROLE_LEGAL_OFFICER", "READ", elev_now + 600))
			with data.rules as elev_rules_mock
	}
}

# --- client-document erasure (GDPR): compliance / counsel only, humans only ---

compliance_officer := {"service_account": false, "type": "HUMAN", "id": "u-comp", "roles": ["ROLE_COMPLIANCE"]}

legal_counsel := {"service_account": false, "type": "HUMAN", "id": "u-lc", "roles": ["ROLE_LEGAL_COUNSEL"]}

test_client_document_erase_compliance_and_counsel_only if {
	rest.allow with input as {"principal": compliance_officer, "action": "account.protected.client-document-erase", "resource": "d"}
	rest.allow with input as {"principal": legal_counsel, "action": "account.protected.client-document-erase", "resource": "d"}
	every p in [operator, supervisor, legal_intake, legal_officer, legal_approver, admin, viewer] {
		not rest.allow with input as {"principal": p, "action": "account.protected.client-document-erase", "resource": "d"}
			with data.rules as rules_mock
	}
	not rest.allow with input as {"principal": object.union(legal_machine, {"roles": ["ROLE_COMPLIANCE"]}), "action": "account.protected.client-document-erase", "resource": "d"}
		with data.rules as rules_mock
	not rest.allow with input as {"principal": edge_sa, "action": "account.protected.client-document-erase", "resource": "d"}
		with data.rules as rules_mock
}

inventory_input(p) := {"principal": p, "action": "account.protected.client-document-inventory", "resource": "r"}

# One check per governance document: the mock, and the real generated data (matrix and read-any).
test_client_document_inventory_compliance_and_counsel_only if {
	every p in [compliance_officer, legal_counsel] {
		rest.allow with input as inventory_input(p)
	}
	every p in [operator, supervisor, admin, viewer, auditor_rd, legal_intake, legal_officer, legal_approver] {
		not rest.allow with input as inventory_input(p)
		not rest.allow with input as inventory_input(p) with data.rules as rules_mock
	}
}

# Holding the granted role does not help a machine: the veto wins.
test_client_document_inventory_denies_every_machine if {
	every p in [edge, edge_sa, shared, legal_machine, pension, sdd_sa, billing_sa, sa_api("interest")] {
		every roles in [p.roles, ["ROLE_COMPLIANCE", "ROLE_LEGAL_COUNSEL", "ROLE_OPERATOR", "ROLE_ADMIN"]] {
			not rest.allow with input as inventory_input(object.union(p, {"roles": roles}))
		}
	}
}

# --- elevation (ADR-0406): erasure is not part of an elevation ---

elevatable_legal_roles := ["ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"]

elevation_attrs(access, roles, ttl_seconds) := {
	"admin_elevation_id": "e-1",
	"admin_elevation_access": access,
	"admin_elevation_roles": roles,
	"admin_elevation_expires_at": (time.now_ns() / 1000000000) + ttl_seconds,
}

elevated_input(action, roles, attributes) := {
	"principal": {"service_account": false, "type": "HUMAN", "id": "u-adm", "roles": array.concat(["ROLE_ADMIN"], roles)},
	"action": action,
	"resource": "d",
	"attributes": attributes,
}

erase := "account.protected.client-document-erase"

test_elevation_write_denied_client_document_erase_in_every_legal_role if {
	every role in elevatable_legal_roles {
		not rest.allow with input as elevated_input(erase, [role], elevation_attrs("WRITE", [role], 600))
	}
	not rest.allow with input as elevated_input(erase, elevatable_legal_roles, elevation_attrs("WRITE", elevatable_legal_roles, 600))
}

# The veto covers every allow reason: here the role matrix grants the action as well.
test_elevation_denied_client_document_erase_through_the_matrix if {
	matrix := {"ROLE_ADMIN": {"grant": [erase]}}

	# control: without an elevation attribute the same matrix line allows it
	rest.allow.reason == "matrix-allows" with input as elevated_input(erase, [], {})
		with data.rules.authz.role_action_matrix as matrix
	not rest.allow with input as elevated_input(erase, ["ROLE_LEGAL_OFFICER"], elevation_attrs("WRITE", ["ROLE_LEGAL_OFFICER"], 600))
		with data.rules.authz.role_action_matrix as matrix
}

test_elevation_read_expired_or_malformed_denied_client_document_erase if {
	counsel := ["ROLE_LEGAL_COUNSEL"]
	valid := elevation_attrs("WRITE", counsel, 600)
	every attributes in [
		elevation_attrs("READ", counsel, 600),
		elevation_attrs("WRITE", counsel, -5),
		elevation_attrs("OTHER", counsel, 600),
		elevation_attrs(null, counsel, 600),
		elevation_attrs("WRITE", [], 600),
		elevation_attrs("WRITE", "ROLE_LEGAL_COUNSEL", 600),
		object.union(valid, {"admin_elevation_expires_at": "later"}),
		object.union(valid, {"admin_elevation_id": ""}),
		json.remove(valid, ["/admin_elevation_id"]),
		{"admin_elevation_access": "WRITE"},
		{"admin_elevation_id": null},
		{"admin_elevation_unknown": false},
	] {
		not rest.allow with input as elevated_input(erase, counsel, attributes)
	}
}

test_client_document_erase_without_elevation_unchanged if {
	every p in [compliance_officer, legal_counsel] {
		rest.allow.reason == "legal-protected-account" with input as {"principal": p, "action": erase, "resource": "d", "attributes": {}}
	}
}

test_elevation_write_counsel_keeps_client_document_inventory if {
	rest.allow.reason == "legal-protected-account" with input as elevated_input("account.protected.client-document-inventory", ["ROLE_LEGAL_COUNSEL"], elevation_attrs("WRITE", ["ROLE_LEGAL_COUNSEL"], 600))
}

# --- ADR-0406: the decision for every action of the protection status and client documents -------
# Uses the real lists, so an entry moved or removed in rules.yaml turns this red.
client_document_decisions := {
	"account.protected.status": {"role": "ROLE_LEGAL_OFFICER", "READ": true, "WRITE": true},
	"account.protected.partyStatus": {"role": "ROLE_LEGAL_OFFICER", "READ": true, "WRITE": true},
	"account.protected.client-document-inventory": {"role": "ROLE_LEGAL_COUNSEL", "READ": true, "WRITE": true},
	"account.protected.client-document": {"role": "ROLE_LEGAL_OFFICER", "READ": false, "WRITE": true},
	"account.protected.client-document-erase": {"role": "ROLE_LEGAL_COUNSEL", "READ": false, "WRITE": false},
}

client_document_allowed(principal, action, attrs) if {
	decision := rest.allow with input as elev_input(principal, action, attrs)
	decision.allow == true
}

test_client_document_elevation_decisions if {
	every action, want in client_document_decisions {
		every access in ["READ", "WRITE"] {
			got := {true | client_document_allowed(elevated_admin(want.role), action, elev_attrs(want.role, access, elev_now + 600))}
			got == {true | want[access]}
		}
	}
}

# The role holds each action and a plain admin holds none, so the table above is about elevation.
test_client_document_actions_without_elevation if {
	every action, want in client_document_decisions {
		client_document_allowed({"service_account": false, "type": "HUMAN", "id": "u-legal", "roles": [want.role]}, action, {})
		not client_document_allowed(admin, action, {})
	}
}

# Two independent guards keep erasure out of an elevation. With both in place a plain denial does not
# show that either works, so each has a test that only it can satisfy.
erase_control := "account.protected.client-document"

# Guard 1, the exclusion list in rules.yaml. An unlisted action would be refused as well, so this
# asserts the decision itself, and that the shared veto refuses it without the account rule: the
# probe is the control action, which the account rule does not name.
test_client_document_erase_is_on_the_exclusion_list if {
	config := data.rules.admin_elevation
	erase in config.excluded_actions
	not erase in config.read_actions
	not erase in config.write_actions
	attempt := elev_input(elevated_admin("ROLE_LEGAL_OFFICER"), erase_control, elev_attrs("ROLE_LEGAL_OFFICER", "WRITE", elev_now + 600))
	rest.allow.allow with input as attempt
	not rest.allow.allow with input as attempt
		with data.rules.admin_elevation.excluded_actions as array.concat(config.excluded_actions, [erase_control])
}

# Guard 2, the account rule. The action is taken off the exclusion list and listed as READ and as
# WRITE, so nothing but that rule can refuse it.
test_client_document_erase_denied_by_the_account_rule_alone if {
	config := data.rules.admin_elevation
	others := [action | some action in config.excluded_actions; action != erase]
	every list in ["read_actions", "write_actions"] {
		opened := object.union(config, {"excluded_actions": others, list: array.concat(config[list], [erase])})
		rest.admin_elevation_config_valid with data.rules.admin_elevation as opened
		attrs := elev_attrs("ROLE_LEGAL_COUNSEL", "WRITE", elev_now + 600)
		not rest.allow.allow with input as elev_input(elevated_admin("ROLE_LEGAL_COUNSEL"), erase, attrs)
			with data.rules.admin_elevation as opened

		# control: the same lists let the same person through to the neighbouring action
		rest.allow.allow with input as elev_input(elevated_admin("ROLE_LEGAL_COUNSEL"), "account.protected.client-document-inventory", attrs)
			with data.rules.admin_elevation as opened
	}
}

# --- #15724: swift-service reads one account before an MT103 release and does nothing else ---

test_swift_account_read_needs_the_exact_machine_identity if {
	rest.allow.reason == "service-swift-account-read" with input as {"principal": sa_api("swift"), "action": "account.read"}
		with data.rules as b5_rules

	# A person, or another machine, does not get the grant by resembling the name.
	every p in [
		sa_api("swift-x"),
		sa_api("swif"),
		object.union(sa_api("swift"), {"service_account": false}),
		object.union(sa_api("swift"), {"type": "ANONYMOUS"}),
	] {
		not "service-swift-account-read" in rest.allowed_reasons with input as {"principal": p, "action": "account.read"}
			with data.rules as b5_rules
	}
}

# ADR-0406 D7: the verification endpoint refuses remote case grants. Even if a caller
# forwards an approved, correctly formed grant, it cannot authorize a different service.
restricted_attrs(role, access) := object.union(elev_attrs(role, access, elev_now + 600), {
	"admin_elevation_restricted": true,
	"admin_elevation_restricted_case_id": "11111111-2222-4333-8444-555555555555",
	"admin_elevation_approved": true,
	"admin_elevation_granted_at": elev_now - 60,
})

restricted_admin(role) := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN", role, "legal:restricted"]}

test_case_grant_denies_even_ordinary_account_reads if {
	every action, want in client_document_decisions {
		every access in ["READ", "WRITE"] {
			attrs := restricted_attrs(want.role, access)
			rest.admin_elevation_restricted_live with input as elev_input(restricted_admin(want.role), action, attrs)
			not client_document_allowed(restricted_admin(want.role), action, attrs)
		}
	}
}

# A configuration mistake cannot move an account write into one case.
test_case_grant_cannot_be_extended_to_account_write if {
	config := data.rules.admin_elevation
	attrs := restricted_attrs("ROLE_LEGAL_OFFICER", "WRITE")
	attempt := elev_input(restricted_admin("ROLE_LEGAL_OFFICER"), erase_control, attrs)
	rest.allow.allow with input as elev_input(elevated_admin("ROLE_LEGAL_OFFICER"), erase_control, elev_attrs("ROLE_LEGAL_OFFICER", "WRITE", elev_now + 600))
	not rest.allow.allow with input as attempt
	not rest.allow.allow with input as attempt
		with data.rules.admin_elevation.excluded_actions as array.concat(config.excluded_actions, [erase_control])
}

test_case_grant_cannot_erase_or_inspect_documents_even_if_reclassified if {
	config := data.rules.admin_elevation
	opened := object.union(config, {
		"excluded_actions": [action | some action in config.excluded_actions; action != erase],
		"write_actions": array.concat(config.write_actions, [erase]),
	})
	attrs := restricted_attrs("ROLE_LEGAL_COUNSEL", "WRITE")
	every action in [erase, "account.protected.client-document-inventory"] {
		not rest.allow.allow with input as elev_input(restricted_admin("ROLE_LEGAL_COUNSEL"), action, attrs)
			with data.rules.admin_elevation as opened
	}
}

# --- ADR-0374 D5: payment limit reservations belong to the three rails only ---

payment_limit_rails := {"domestic-payment", "sepa-payment", "sepa-instant"}

payment_limit_test_actions := {"account.paymentLimit.reserve", "account.paymentLimit.finalize"}

test_rails_may_reserve_and_settle_payment_limits_and_nothing_else if {
	every name in payment_limit_rails {
		every action in payment_limit_test_actions {
			rest.allow with input as {"principal": sa_api(name), "action": action}
				with data.rules as b5_rules
		}
		every action in b5_all_account_actions {
			not rest.allow with input as {"principal": sa_api(name), "action": action}
				with data.rules as b5_rules
		}
	}
}

test_nobody_else_may_touch_payment_limits if {
	every principal in [operator, admin, edge, shared, sa_api("psd2"), sa_api("swift")] {
		every action in payment_limit_test_actions {
			not rest.allow with input as {"principal": principal, "action": action}
				with data.rules as b5_rules
		}
	}
}

# Only machines call these, so a second approver could never be asked. `finalize` is not a four-eyes verb.
payment_limit_four_eyes_rules := object.union(b5_rules, {
	"four_eyes": {"verbs": ["release", "settle"]},
	"money_path_services": ["openbank-account-service"],
})

test_payment_limit_actions_never_need_a_second_approver if {
	# The control: this data does flag a verb on the list.
	rest.four_eyes_required with input as {"principal": sa_api("domestic-payment"), "action": "account.settle"}
		with data.rules as payment_limit_four_eyes_rules
	every name in payment_limit_rails {
		every action in payment_limit_test_actions {
			not rest.four_eyes_required with input as {"principal": sa_api(name), "action": action}
				with data.rules as payment_limit_four_eyes_rules
		}
	}
}
