# SPDX-License-Identifier: Apache-2.0
# Unit tests for party_rest_ext.rego (#10486 batch 3).
#
# Run EXPLICITLY by file, WITH the base policy (the pair the sidecar mounts):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/party/party_rest_ext.rego \
#            openbank-infra/gitops/components/party/party_rest_ext_test.rego

package openbank.rest

import rego.v1

kyb := {"service_account": true, "client_id": "openbank-kyb", "type": "HUMAN", "id": "service-account-openbank-kyb", "roles": ["ROLE_API"]}

interest := {"type": "HUMAN", "id": "service-account-openbank-interest", "roles": ["ROLE_API"]}

other_api_sa := {"service_account": true, "client_id": "openbank-mcp-service", "type": "HUMAN", "id": "service-account-openbank-mcp-service", "roles": ["ROLE_API"]}

shared_api_only := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_API"]}

kyc_analyst := {"service_account": false, "type": "HUMAN", "id": "u-kyc", "roles": ["ROLE_KYC"]}

viewer := {"service_account": false, "type": "HUMAN", "id": "u-view", "roles": ["ROLE_VIEWER"]}

# --- must-ALLOW: kyb's own principal, exactly its two actions ---

test_kyb_creates_entity_party if {
	allow.allow with input as {"principal": kyb, "action": "party.create"}
}

test_kyb_grants_mandate if {
	allow.allow with input as {"principal": kyb, "action": "party.mandate.grant"}
}

# --- must-DENY: every other party write for kyb ---

test_kyb_granted_no_other_party_write if {
	every action in {"party.update", "party.merge", "party.consent.update", "party.mandate.revoke", "party.approval.decide", "party:resolve"} {
		not allow.allow with input as {"principal": kyb, "action": action}
	}
}

# --- must-DENY: another ROLE_API service account, and the shared client once it is ROLE_API only ---

test_other_role_api_service_account_denied if {
	every action in {"party.create", "party.mandate.grant"} {
		not allow.allow with input as {"principal": other_api_sa, "action": action}
	}
}

test_shared_client_with_role_api_only_denied if {
	every action in {"party.create", "party.mandate.grant"} {
		not allow.allow with input as {"principal": shared_api_only, "action": action}
	}
}

# --- staff keep working ---

test_kyc_analyst_creates_party if {
	"kyc-party-create" in allowed_reasons with input as {"principal": kyc_analyst, "action": "party.create"}
}

test_kyc_analyst_rule_does_not_reach_other_writes if {
	reasons := allowed_reasons with input as {"principal": kyc_analyst, "action": "party.merge"}
	not reasons["kyc-party-create"]
}

test_viewer_may_not_create_party if {
	not allow.allow with input as {"principal": viewer, "action": "party.create"}
}

# --- customer-edge is also a named party creator for individual onboarding ---

test_edge_creates_party if {
	"service-edge-party-m2m" in allowed_reasons with input as {"principal": {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}, "action": "party.create"}
}

test_edge_keeps_consent_update if {
	"service-edge-party-m2m" in allowed_reasons with input as {"principal": {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_API"]}, "action": "party.consent.update"}
}

# #10486 batch 8
b8deleg_sa(id) := {"service_account": true, "client_id": trim_prefix(id, "service-account-"), "type": "HUMAN", "id": id, "roles": ["ROLE_API"]}

test_b8deleg_own_identity_reads if {
	every action in {"party.mandate.read"} {
		"service-delegation-mandate-read" in allowed_reasons with input as {"principal": b8deleg_sa("service-account-openbank-delegation"), "action": action}
	}
}

test_b8deleg_own_identity_never_writes if {
	every action in {"party.mandate.create", "party.update"} {
		not "service-delegation-mandate-read" in allowed_reasons with input as {"principal": b8deleg_sa("service-account-openbank-delegation"), "action": action}
	}
}

test_b8deleg_other_api_identity_gets_nothing if {
	every action in {"party.mandate.read"} {
		not "service-delegation-mandate-read" in allowed_reasons with input as {"principal": b8deleg_sa("service-account-openbank-services"), "action": action}
	}
}

# --- must-ALLOW / must-DENY: interest-service's own principal, exactly the one read (ADR-0339 B) ---

test_interest_reads_aml_profile if {
	allow.allow with input as {"principal": interest, "action": "party.amlProfile.read"}
}

test_interest_granted_no_other_party_action if {
	every action in {"party.create", "party.update", "party.merge", "party.consent.update", "party.mandate.grant", "party.mandate.read", "party:resolve"} {
		not allow.allow with input as {"principal": interest, "action": action}
	}
}

test_interest_rule_is_identity_pinned if {
	not allow.allow with input as {"principal": other_api_sa, "action": "party.amlProfile.read"}
	not allow.allow with input as {"principal": shared_api_only, "action": "party.amlProfile.read"}
}

# --- must-ALLOW / must-DENY: tax-reporting's own principal, exactly the TIN boundary (ADR-0340 B1) ---

tax_reporting := {"type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]}

test_tax_reporting_reads_party_tax_facts if {
	allow.allow with input as {"principal": tax_reporting, "action": "party.reporting.taxFacts"}
}

test_tax_reporting_granted_no_other_party_action if {
	every action in {"party.create", "party.update", "party.merge", "party.amlProfile.read", "party.mandate.grant", "party:resolve"} {
		not allow.allow with input as {"principal": tax_reporting, "action": action}
	}
}

test_tax_reporting_tax_facts_rule_is_identity_pinned if {
	not allow.allow with input as {"principal": other_api_sa, "action": "party.reporting.taxFacts"}
	not allow.allow with input as {"principal": shared_api_only, "action": "party.reporting.taxFacts"}
	not allow.allow with input as {"principal": viewer, "action": "party.reporting.taxFacts"}
}

# Current PEP marker must be explicit true with the matching client. Absent is the
# deliberate legacy ABI; explicit null is malformed and must not borrow that path.
tax_reporting_guard_identity := {"type": "HUMAN", "id": "service-account-openbank-tax-reporting", "roles": ["ROLE_API"]}

test_tax_reporting_current_and_absent_legacy_allowed if {
	every principal in [tax_reporting_guard_identity, object.union(tax_reporting_guard_identity, {"service_account": true, "client_id": "openbank-tax-reporting"})] {
		allow.allow with input as {"principal": principal, "action": "party.reporting.taxFacts"}
	}
}

test_tax_reporting_explicit_null_marker_denied if {
	not allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, {"service_account": null, "client_id": "openbank-tax-reporting"}), "action": "party.reporting.taxFacts"}
}

test_tax_reporting_false_or_bad_client_binding_denied if {
	every changed in [
		{"service_account": false, "client_id": "openbank-tax-reporting"},
		{"service_account": true, "client_id": "another-client"},
		{"service_account": true},
		{"service_account": true, "client_id": "openbank-tax-reporting", "id": "service-account-another-client"},
	] {
		not allow.allow with input as {"principal": object.union(tax_reporting_guard_identity, changed), "action": "party.reporting.taxFacts"}
	}
}

test_statutory_representation_separates_publisher_and_reader if {
    delegation := {"service_account": true, "client_id": "openbank-delegation", "type": "HUMAN", "id": "service-account-openbank-delegation", "roles": ["ROLE_API"]}
    allow.allow with input as {"principal": kyb, "action": "party.statutory-representation.publish"}
    allow.allow with input as {"principal": delegation, "action": "party.statutory-representation.inspect"}
    not allow.allow with input as {"principal": kyb, "action": "party.statutory-representation.inspect"}
    not allow.allow with input as {"principal": delegation, "action": "party.statutory-representation.publish"}
    every principal in {shared_api_only, other_api_sa, kyc_analyst, viewer} {
        not allow.allow with input as {"principal": principal, "action": "party.statutory-representation.publish"}
        not allow.allow with input as {"principal": principal, "action": "party.statutory-representation.inspect"}
    }
}

test_party_pii_reveal_requires_kyc_or_admin_human if {
	allow.allow with input as {"principal": kyc_analyst, "action": "party.pii.reveal"}
	admin := object.union(kyc_analyst, {"roles": ["ROLE_ADMIN"]})
	allow.allow with input as {"principal": admin, "action": "party.pii.reveal"}
	operator := object.union(kyc_analyst, {"roles": ["ROLE_OPERATOR"]})
	not allow.allow with input as {"principal": operator, "action": "party.pii.reveal"}
	not allow.allow with input as {"principal": viewer, "action": "party.pii.reveal"}
	machine_admin := object.union(admin, {"service_account": true})
	not allow.allow with input as {"principal": machine_admin, "action": "party.pii.reveal"}
}

test_party_full_record_requires_dpo_or_admin_human if {
	every action in {"party.gdprExport.full", "party.gdprExport.approval.inspect", "party.gdprExport.approval.decide"} {
		every role in {"ROLE_ADMIN", "ROLE_DPO"} {
			person := object.union(viewer, {"roles": [role]})
			allow.allow with input as {"principal": person, "action": action}
			machine := object.union(person, {"service_account": true})
			not allow.allow with input as {"principal": machine, "action": action}
		}
		every role in {"ROLE_OPERATOR", "ROLE_KYC", "ROLE_VIEWER", "ROLE_COMPLIANCE", "ROLE_API"} {
			person := object.union(viewer, {"roles": [role]})
			not allow.allow with input as {"principal": person, "action": action}
		}
	}
}

test_the_shared_approval_queue_stays_with_operators if {
	every action in {"party.approval.read", "party.approval.decide"} {
		operator := object.union(viewer, {"roles": ["ROLE_OPERATOR"]})
		allow.allow with input as {"principal": operator, "action": action}
		dpo := object.union(viewer, {"roles": ["ROLE_DPO"]})
		not allow.allow with input as {"principal": dpo, "action": action}
	}
}

test_native_passkey_age_authority_is_exact if {
	admin := {"service_account": false, "type": "HUMAN", "id": "admin-fixture", "roles": ["ROLE_ADMIN"]}
	operator := {"service_account": false, "type": "HUMAN", "id": "operator-fixture", "roles": ["ROLE_OPERATOR"]}
	edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}
	edge_wrong_role := object.union(edge, {"roles": ["ROLE_API"]})
	other_workload := object.union(edge, {"id": "service-account-openbank-services", "client_id": "openbank-services"})
	every action in {"party.mcpNativePasskeyAgeException.inspect", "party.mcpNativePasskeyAgeException.manage", "party.mcpNativePasskeyAgePolicy.inspect", "party.mcpNativePasskeyAgePolicy.manage"} {
		allow.allow with input as {"principal": admin, "action": action}
		not allow.allow with input as {"principal": operator, "action": action}
		not allow.allow with input as {"principal": edge, "action": action}
	}
	every action in {"party.mcpNativePasskeyAgeException.effective", "party.mcpNativePasskeyAgePolicy.effective"} {
		allow.allow with input as {"principal": edge, "action": action}
		not allow.allow with input as {"principal": shared_api_only, "action": action}
		not allow.allow with input as {"principal": operator, "action": action}
		not allow.allow with input as {"principal": other_workload, "action": action}
		not allow.allow with input as {"principal": edge_wrong_role, "action": action}
	}
}

# --- GDPR Art. 17 follow-up (#15755) ---

compliance := {"service_account": false, "type": "HUMAN", "id": "u-comp", "roles": ["ROLE_COMPLIANCE"]}

test_compliance_manages_erasure_holds if {
	every action in {"party.erasure.inspect", "party.erasureHold.inspect", "party.erasureHold.manage"} {
		allow.allow with input as {"principal": compliance, "action": action}
	}
}

test_an_administrator_reads_the_outcome_but_does_not_manage_holds if {
	admin := {"service_account": false, "type": "HUMAN", "id": "u-admin", "roles": ["ROLE_ADMIN", "ROLE_OPERATOR"]}
	allow.allow with input as {"principal": admin, "action": "party.erasure.inspect"}
	not allow.allow with input as {"principal": admin, "action": "party.erasureHold.manage"}
}

test_no_machine_reaches_the_erasure_actions if {
	shared := {
		"service_account": true, "client_id": "openbank-services", "type": "HUMAN",
		"id": "service-account-openbank-services", "roles": ["ROLE_API", "ROLE_OPERATOR", "ROLE_COMPLIANCE", "ROLE_ADMIN"],
	}
	every action in {"party.erasure.inspect", "party.erasureHold.inspect", "party.erasureHold.manage"} {
		not allow.allow with input as {"principal": shared, "action": action}
	}
}

# --- psd2-service: the payer name and nothing else (#15016) ---

psd2 := {"service_account": true, "client_id": "openbank-psd2", "type": "HUMAN", "id": "service-account-openbank-psd2", "roles": ["ROLE_API"]}

test_psd2_reads_payer_name if {
	allow.allow with input as {"principal": psd2, "action": "party.payer-name.disclose"}
}

test_psd2_granted_no_other_party_action if {
	every action in {"party.read", "party.list", "party.create", "party.update", "party.merge", "party.amlProfile.read", "party.mandate.read", "party.reporting.taxFacts", "party.pii.reveal", "party.erasure.inspect", "party.erasureHold.inspect", "party.erasureHold.manage", "party.gdprExport.full", "party.gdprExport.approval.decide", "party.gdprExport.approval.inspect"} {
		not allow.allow with input as {"principal": psd2, "action": action}
	}
}

test_payer_name_is_for_psd2_only if {
	operator := object.union(viewer, {"roles": ["ROLE_OPERATOR", "ROLE_ADMIN"]})
	operator_machine := object.union(shared_api_only, {"roles": ["ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN"]})
	every principal in [other_api_sa, shared_api_only, kyc_analyst, viewer, kyb, operator, operator_machine, object.union(psd2, {"client_id": "another-client"}), object.union(psd2, {"service_account": null})] {
		not allow.allow with input as {"principal": principal, "action": "party.payer-name.disclose"}
	}
}

# --- customer-edge: the phone directory lookup, closed to staff and to every other machine ---

directory_edge := {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]}

test_edge_looks_up_the_phone_directory if {
	allow.allow with input as {"principal": directory_edge, "action": "party.directory.lookup"}
}

test_phone_directory_is_for_the_edge_only if {
	operator := object.union(viewer, {"roles": ["ROLE_OPERATOR"]})
	admin := object.union(viewer, {"roles": ["ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_KYC", "ROLE_COMPLIANCE"]})
	operator_machine := object.union(shared_api_only, {"roles": ["ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN"]})
	named_like_edge := object.union(viewer, {"id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]})
	every principal in [viewer, kyc_analyst, operator, admin, operator_machine, other_api_sa, shared_api_only, kyb, named_like_edge, object.union(directory_edge, {"client_id": "another-client"})] {
		not allow.allow with input as {"principal": principal, "action": "party.directory.lookup"}
	}
}

# Known-positive for the operator above: the exclusion is this one action, not the operator rule.
test_operator_keeps_the_other_party_writes if {
	allow.allow with input as {"principal": object.union(viewer, {"roles": ["ROLE_OPERATOR"]}), "action": "party.update"}
}
