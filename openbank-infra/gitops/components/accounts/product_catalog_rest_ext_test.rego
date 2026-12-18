# SPDX-License-Identifier: Apache-2.0
# Unit tests for product_catalog_rest_ext.rego (issue #12823).
#
# Run EXPLICITLY by file (the sibling *-opa-bundle.yaml is not valid rego):
#   opa test openbank-libs/governance/policies/rest.rego \
#            openbank-infra/gitops/components/accounts/product_catalog_rest_ext.rego \
#            openbank-infra/gitops/components/accounts/product_catalog_rest_ext_test.rego

package openbank.rest_test

import rego.v1

import data.openbank.rest

human(id, roles) := {"type": "HUMAN", "id": id, "roles": roles, "attributes": {}, "service_account": false}

machine(id, roles) := object.union(human(id, roles), {
	"service_account": true,
	"client_id": trim_prefix(id, "service-account-"),
})

decide(principal, action) := d if {
	d := rest.allow with input as {
		"principal": principal,
		"action": action,
		"resource": {"id": "p1"},
	}
}

test_fincrime_reviewer_can_decide_but_cannot_author_or_publish if {
	aml := human("synthetic-aml-reviewer", ["ROLE_COMPLIANCE", "FINCRIME_AML_APPROVER"])
	fraud := human("synthetic-fraud-reviewer", ["ROLE_RISK", "FINCRIME_FRAUD_APPROVER"])
	decide(aml, "catalog.revisionApproval.decide").allow
	decide(fraud, "catalog.revisionApproval.decide").allow
	not decide(aml, "catalog.author").allow
	not decide(fraud, "catalog.publish").allow
}

test_fincrime_review_requires_derived_human_authority if {
	not decide(human("synthetic-risk-reviewer", ["ROLE_RISK"]), "catalog.revisionApproval.decide").allow
	not decide(machine("service-account-openbank-fraud", ["ROLE_API", "FINCRIME_FRAUD_APPROVER"]), "catalog.revisionApproval.decide").allow
}

# Endpoint RBAC admitting ROLE_API is not an OPA grant. Preserve the shared policy's
# named caller + scope boundary instead of restoring the original blanket API intent.
test_api_role_alone_does_not_grant_catalog_reads if {
	not decide(machine("service-account-openbank-account", ["ROLE_API"]), "catalog.read").allow
	not decide(machine("service-account-openbank-lending", ["ROLE_API"]), "catalog.list").allow
	not decide(machine("service-account-openbank-services", ["ROLE_API", "CATALOG_SCOPE_READ"]), "catalog.read").allow
	not decide(machine("service-account-openbank-pension", ["ROLE_API"]), "catalog.read").allow
}

test_interest_snapshot_reader_has_only_catalog_read if {
	actor := machine("service-account-openbank-interest", ["ROLE_API", "CATALOG_SCOPE_READ"])
	decision := decide(actor, "catalog.read")
	decision.allow
	decision.reason == "service-interest-catalog-read"
	every action in [
		"catalog.list",
		"catalog.passportGrant.read",
		"catalog.passportGrant.list",
		"catalog.create",
		"catalog.update",
		"catalog.author",
		"catalog.publish",
		"catalog.publish-ir",
		"catalog.revisionApproval.decide",
	] {
		not decide(actor, action).allow
	}
}

test_interest_snapshot_reader_requires_verified_identity_role_and_scope if {
	actor := machine("service-account-openbank-interest", ["ROLE_API", "CATALOG_SCOPE_READ"])
	every candidate in [
		object.union(actor, {"roles": ["ROLE_API"]}),
		object.union(actor, {"roles": ["CATALOG_SCOPE_READ"]}),
		object.union(actor, {"client_id": "openbank-other"}),
		object.remove(actor, ["client_id"]),
		object.union(actor, {"service_account": false}),
		object.remove(actor, ["service_account", "client_id"]),
		machine("service-account-openbank-other", ["ROLE_API", "CATALOG_SCOPE_READ"]),
	] {
		not decide(candidate, "catalog.read").allow
	}
}

test_named_scoped_pension_read_keeps_shared_reason if {
	decision := decide(machine("service-account-openbank-pension", ["ROLE_API", "CATALOG_SCOPE_READ"]), "catalog.read")
	decision.allow
	decision.reason == "pension-catalog-m2m-read"
}

test_viewer_reads if {
	decide(human("vera", ["ROLE_VIEWER"]), "catalog.read").allow
}

test_machine_or_unknown_viewer_is_not_human_staff if {
	base := human("renamed-viewer", ["ROLE_VIEWER"])
	every actor in [
		object.union(base, {"service_account": true, "client_id": "openbank-other"}),
		object.union(base, {"service_account": null}),
		object.remove(base, ["service_account"]),
	] {
		not decide(actor, "catalog.read").allow
	}
}

test_operator_reads_via_base if {
	decide(human("olga", ["ROLE_OPERATOR"]), "catalog.read").allow
}

test_synthetic_journey_reads if {
	decide(machine("service-account-openbank-synthetic-catalog-read", ["CATALOG_SCOPE_READ"]), "catalog.list").allow
}

test_scope_read_alone_is_not_a_general_grant if {
	not decide(machine("service-account-openbank-other", ["CATALOG_SCOPE_READ"]), "catalog.read").allow
}

test_anonymous_denied if {
	not rest.allow.allow with input as {
		"principal": {"type": "ANONYMOUS", "id": "anonymous", "roles": []},
		"action": "catalog.read",
	}
}

test_customer_denied if {
	not decide(human("cust", ["ROLE_CUSTOMER"]), "catalog.read").allow
}

test_staff_authors_and_publishes if {
	decide(human("olga", ["ROLE_OPERATOR"]), "catalog.author").allow
	decide(human("adam", ["ROLE_ADMIN"]), "catalog.create").allow
	decide(human("ann", ["CATALOG_SCOPE_AUTHOR"]), "catalog.update").allow
	decide(human("pete", ["CATALOG_SCOPE_PUBLISH"]), "catalog.publish").allow
}

test_author_scope_cannot_publish if {
	not decide(human("ann", ["CATALOG_SCOPE_AUTHOR"]), "catalog.publish").allow
}

test_api_caller_cannot_write if {
	not decide(machine("service-account-openbank-account", ["ROLE_API"]), "catalog.update").allow
	not decide(human("vera", ["ROLE_VIEWER"]), "catalog.publish").allow
}

test_service_account_with_operator_cannot_write if {
	not decide(machine("service-account-openbank-edge", ["ROLE_OPERATOR"]), "catalog.author").allow
	not decide(machine("service-account-openbank-edge", ["ROLE_OPERATOR"]), "catalog.publish").allow
}

test_ai_agent_cannot_write if {
	not rest.allow.allow with input as {
		"principal": {"type": "AI_AGENT", "id": "agent:copilot", "roles": ["ROLE_OPERATOR"]},
		"action": "catalog.publish",
		"resource": {"id": "p1"},
	}
}

# These drive the complete allow decision, including shared reasons and prohibitions.
test_named_synthetic_requires_verified_client if {
	base := machine("service-account-openbank-synthetic-catalog-read", ["CATALOG_SCOPE_READ"])
	every fields in [
		{"service_account": false},
		{"service_account": null},
		{"client_id": "openbank-other"},
		{"client_id": null},
	] {
		not decide(object.union(base, fields), "catalog.read").allow
	}
	not decide(object.remove(base, ["client_id"]), "catalog.read").allow
}

test_named_synthetic_absent_marker_retains_legacy_read if {
	legacy := object.remove(
		machine("service-account-openbank-synthetic-catalog-read", ["CATALOG_SCOPE_READ"]),
		["service_account", "client_id"],
	)
	decide(legacy, "catalog.read").allow
}

test_catalog_staff_rejects_renamed_machine_and_unknown_markers if {
	base := human("renamed-machine", ["CATALOG_SCOPE_AUTHOR", "CATALOG_SCOPE_PUBLISH"])
	every actor in [
		object.union(base, {"service_account": true, "client_id": "openbank-other"}),
		object.union(base, {"service_account": null}),
		object.remove(base, ["service_account"]),
	] {
		not decide(actor, "catalog.author").allow
		not decide(actor, "catalog.publish").allow
	}
}

# --- service-named-catalog-read: the four named readers, never the shared client ---

named_reader(name) := {"service_account": true, "client_id": trim_prefix(name, "service-account-"), "type": "HUMAN", "id": name, "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}

test_named_readers_read_catalog if {
	every name in ["service-account-openbank-card-issuance", "service-account-openbank-document", "service-account-openbank-billing", "service-account-openbank-lending"] {
		"service-named-catalog-read" in rest.allowed_reasons with input as {"principal": named_reader(name), "action": "catalog.read"}
	}
}

test_named_reader_without_scope_denied if {
	p := object.union(named_reader("service-account-openbank-document"), {"roles": ["ROLE_API"]})
	not "service-named-catalog-read" in rest.allowed_reasons with input as {"principal": p, "action": "catalog.read"}
}

test_named_reader_cannot_list_or_write if {
	every a in ["catalog.list", "catalog.create", "catalog.update"] {
		not "service-named-catalog-read" in rest.allowed_reasons with input as {"principal": named_reader("service-account-openbank-lending"), "action": a}
	}
}

test_shared_services_client_still_denied if {
	p := {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}
	not "service-named-catalog-read" in rest.allowed_reasons with input as {"principal": p, "action": "catalog.read"}
}

# ADR-0341: this client reads revisions at product-catalog, not at account-service.
pension_fund_catalog := machine("service-account-openbank-pension-fund", ["CATALOG_SCOPE_READ"])

test_pension_fund_catalog_read_has_named_reason if {
	decision := decide(pension_fund_catalog, "catalog.read")
	decision.allow
	decision.reason == "service-pension-fund-catalog-read"
}

test_pension_fund_catalog_grant_requires_verified_named_machine if {
	every changed in [
		{"id": "service-account-openbank-pension-fund-other"},
		{"id": "operator"},
		{"client_id": "another-client"},
		{"client_id": null},
		{"service_account": false},
		{"service_account": null},
		{"service_account": "true"},
		{"type": "ANONYMOUS"},
		{"roles": []},
		{"roles": ["ROLE_API"]},
	] {
		not decide(object.union(pension_fund_catalog, changed), "catalog.read").allow
	}
}

test_pension_fund_catalog_grant_has_no_legacy_identity_fallback if {
	every field in ["service_account", "client_id", "id", "roles", "type"] {
		not decide(object.remove(pension_fund_catalog, [field]), "catalog.read").allow
	}
}

test_pension_fund_catalog_grant_is_only_read if {
	every action in ["catalog.list", "catalog.create", "catalog.update", "catalog.author", "catalog.publish", "catalog.pensionApproval.read", "catalog.pensionApproval.decide", "account.read"] {
		not decide(pension_fund_catalog, action).allow
	}
}

test_pension_fund_scope_does_not_grant_other_clients if {
	every caller in ["service-account-openbank-services", "service-account-other"] {
		not decide(machine(caller, ["ROLE_API", "CATALOG_SCOPE_READ"]), "catalog.read").allow
	}

	# lending is a named catalog reader in its own right (service-named-catalog-read), so it may
	# read; what this test pins is that it never does so through the pension-fund grant.
	not "service-pension-fund-catalog-read" in rest.allowed_reasons with input as {
		"principal": machine("service-account-openbank-lending", ["ROLE_API", "CATALOG_SCOPE_READ"]),
		"action": "catalog.read",
		"resource": {"id": "p1"},
	}
}

# --- service-mcp-catalog-read: mcp-service's markets.* reads (ADR-0383 U7) ---

mcp_catalog := machine("service-account-openbank-mcp", ["ROLE_API", "CATALOG_SCOPE_READ"])

test_mcp_lists_and_reads_passport_grants if {
	every a in ["catalog.passportGrant.list", "catalog.passportGrant.read"] {
		decision := decide(mcp_catalog, a)
		decision.allow
		decision.reason == "service-mcp-catalog-read"
	}
}

# Least privilege: the passport-grant actions do not open the rest of the catalog read surface.
test_mcp_denied_general_catalog_reads if {
	every a in ["catalog.list", "catalog.read", "catalog.revisionApproval.read"] {
		not decide(mcp_catalog, a).allow
	}
}

test_mcp_cannot_write_or_approve_catalog if {
	every a in ["catalog.create", "catalog.update", "catalog.author", "catalog.publish", "catalog.approve"] {
		not decide(mcp_catalog, a).allow
	}
}

test_mcp_without_catalog_scope_denied if {
	p := machine("service-account-openbank-mcp", ["ROLE_API"])
	not decide(p, "catalog.passportGrant.read").allow
}

test_mcp_grant_is_identity_bound if {
	every id in ["service-account-openbank-services", "service-account-openbank-mcp-obo", "service-account-openbank-mcpx"] {
		not "service-mcp-catalog-read" in rest.allowed_reasons with input as {"principal": machine(id, ["ROLE_API", "CATALOG_SCOPE_READ"]), "action": "catalog.passportGrant.list", "resource": {"id": "p1"}}
	}
}

test_mcp_grant_needs_service_account_marker if {
	p := object.union(mcp_catalog, {"service_account": false})
	not "service-mcp-catalog-read" in rest.allowed_reasons with input as {"principal": p, "action": "catalog.passportGrant.read", "resource": {"id": "p1"}}
}

# allow as a plain boolean: an undefined decision (no reason fired) reads as false, so two denials
# compare equal instead of both being undefined.
allows(principal, action) := true if {
	decide(principal, action).allow
} else := false

# Splitting the passport-grant actions out takes access from no existing caller: whoever may
# catalog.read / catalog.list may still read / list passport grants.
test_existing_catalog_readers_keep_passport_reads if {
	every pair in [
		[human("staff-viewer", ["ROLE_VIEWER"]), "catalog.list", "catalog.passportGrant.list"],
		[human("staff-viewer", ["ROLE_VIEWER"]), "catalog.read", "catalog.passportGrant.read"],
		[machine("service-account-openbank-lending", ["ROLE_API", "CATALOG_SCOPE_READ"]), "catalog.read", "catalog.passportGrant.read"],
		[machine("service-account-openbank-pension-fund", ["CATALOG_SCOPE_READ"]), "catalog.read", "catalog.passportGrant.read"],
		[machine("service-account-openbank-account", ["ROLE_API", "CATALOG_SCOPE_READ"]), "catalog.read", "catalog.passportGrant.read"],
		[machine("service-account-openbank-pension", ["CATALOG_SCOPE_READ"]), "catalog.read", "catalog.passportGrant.read"],
		[human("operator", ["ROLE_OPERATOR"]), "catalog.read", "catalog.passportGrant.read"],
		[human("admin", ["ROLE_ADMIN"]), "catalog.list", "catalog.passportGrant.list"],
	] {
		allows(pair[0], pair[1]) == allows(pair[0], pair[2])
	}
}

# And the split grants nothing new to a caller who could not read the catalog before.
test_passport_reads_stay_closed_to_non_readers if {
	every p in [
		machine("service-account-openbank-services", ["ROLE_API", "ROLE_OPERATOR"]),
		human("customer-1", ["ROLE_CUSTOMER"]),
		machine("service-account-openbank-finrep", ["ROLE_API"]),
	] {
		every pair in [["catalog.list", "catalog.passportGrant.list"], ["catalog.read", "catalog.passportGrant.read"]] {
			allows(p, pair[0]) == allows(p, pair[1])
		}
	}
}
