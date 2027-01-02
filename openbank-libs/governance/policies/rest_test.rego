# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Unit tests for the REST authorization policy (ADR-0034 D1). Run from repo root:
#   opa test openbank-libs/governance/policies openbank-infra/opa/policies
# (both directories: the agent-charter-allows tests below delegate into
# data.openbank.agents, defined in openbank-infra/opa/policies/agents.rego -- running this
# directory alone leaves that package undefined and those tests fail. build-bundle.sh
# already runs both together; this is only a trap for `opa test` invoked by hand on just
# this directory, as the comment on line 5 used to suggest.)
#
# Mirrors agents_test.rego patterns. Mocks the rules.yaml + bundle-version data so
# the policy is verified in isolation, before it is shipped into a live OPA sidecar.
# The AI_AGENT branch's charter_allowed rule VARIATIONS (which tool bridges to which
# domain, read-vs-write scoping) are covered by agents_test.rego — repeating that
# surface here would just couple the two suites. What IS covered here is the
# end-to-end wiring of that delegation through rest.allow itself (the
# input.tool := input.action translation) — the exact integration a REST-action /
# tool-tier vocabulary mismatch used to break silently.

package openbank.rest_test

import data.openbank.rest

# Mock for rules.yaml bits the policy reads.
rules := {
	"money_path_services": ["ledger", "sepa-payment", "card-payment"],
	"four_eyes": {"verbs": ["transfer", "freeze", "post"]},
}

# Mock mirroring the REAL rules.yaml shape — money_path_services uses the module name
# (openbank-ledger-service), which rest.rego normalises to the action scope (ledger), or
# the money_path_action_prefixes override for the 5 services whose real @Authorize
# prefix differs from that derived name (issue #395). Also carries the feature_flags
# block (issue #419).
rules_real := {
	"money_path_services": [
		"openbank-ledger-service",
		"openbank-sepa-payment",
		"openbank-sepa-instant",
		"openbank-domestic-payment",
		"openbank-clearing-service",
		"openbank-sca-service",
		"openbank-lending-service",
		"openbank-fx-service",
		"openbank-consent-service",
		"openbank-sanctions-service",
		# #15748 PR-1: both are in the real rules.yaml money_path_services; the fixture needs
		# them so the four-eyes exemption tests below can fire the verb clause for the
		# balance.* and transaction.* scopes at all (human-still-flagged would be vacuous
		# without the scope, machine-not-flagged vacuously green).
		"openbank-balance-service",
		"openbank-transaction-service",
	],
	"money_path_action_prefixes": {
		"sepa-payment": ["sepaPayment"],
		"sepa-instant": ["sctInstPayment"],
		# domestic-payment intentionally absent -- its real @Authorize prefix is now
		# domestic-payment.* (kebab-case), matching the derived scope by default
		# (issue #413 audit found a stale override here silently re-breaking it).
		"clearing": ["clearingBatch"],
		"sca": ["device", "scaChallenge"],
	},
	"four_eyes": {
		"verbs": [
			"transfer", "post", "reverse", "freeze", "release", "flip",
			"transitionStatus", "recall", "settle", "disburse", "send", "credit", "debit",
			"collateralRegister", "convert", "grant", "revoke", "clear",
		],
		"actions": ["opsmessage.compose", "party.merge", "campaign.activate", "device.enroll", "scaChallenge.consume"],
		# ADR-0280 / #8360: caller-aware exemptions — the verified M2M identities that
		# must keep flowing while the human path pauses for a second approver.
		"exemptions": {
			"device.enroll": ["service-account-openbank-edge"],
			"scaChallenge.consume": ["service-account-openbank-edge", "service-account-openbank-services"],
			# #15748 PR-1: the five balance/consent/transaction entries, mirroring
			# rules.yaml four_eyes.exemptions EXACTLY (same actions, same ids) — see the
			# admission-bar comment there and the falsification tests below.
			"balance.credit": ["service-account-openbank-settlement", "service-account-openbank-services"],
			"balance.debit": ["service-account-openbank-settlement", "service-account-openbank-services"],
			"consent.grant": ["service-account-openbank-psd2", "service-account-openbank-edge", "service-account-openbank-services"],
			"consent.revoke": ["service-account-openbank-psd2", "service-account-openbank-edge", "service-account-openbank-services"],
			"transaction.reverse": ["service-account-openbank-sepa-payment"],
		},
	},
	"feature_flags": {
		"prohibited_flag_combinations": [
			"sca-enforcement-disabled",
			"sanctions-screening-disabled",
			"aml-screening-disabled",
			"payment-gate-fail-open",
		],
		"money_path_flags": ["instant-payments-enabled", "fx-revaluation-enabled"],
	},
}

bundle := {"version": "v0.0.0-test"}

# ---------------------------------------------------------------------------------------
# Default-deny (ADR-0034 D1): no rule, no allow.
# ---------------------------------------------------------------------------------------
test_default_deny if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "user-1", "type": "HUMAN", "roles": []},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1"},
	}
}

# ---------------------------------------------------------------------------------------
# operator-on-own-tenant: ROLE_OPERATOR may act on resources in their own tenant.
# ---------------------------------------------------------------------------------------
test_allow_operator_on_own_tenant if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "user-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1", "attributes": {"tenant": "t-1"}},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "operator-on-own-tenant"
	decision.policy_version == "v0.0.0-test"
}

# Cross-tenant access is denied — operator-on-own-tenant rule requires matching tenants.
test_deny_operator_on_other_tenant if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "user-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1", "attributes": {"tenant": "t-2"}},
	}
}

# ---------------------------------------------------------------------------------------
# compliance-read-any: ROLE_COMPLIANCE may read across tenants (audit duty).
# ---------------------------------------------------------------------------------------
test_allow_compliance_read_any if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "user-c", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"]},
		"action": "party.read",
		"resource": {"type": "party", "id": "p-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "compliance-read-any"
}

# Compliance role cannot write — only the *.read suffix is permitted by this rule.
test_deny_compliance_write if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "user-c", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"]},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1"},
	}
}

# ---------------------------------------------------------------------------------------
# party-self-service: a party may list/read its own resources.
# Covers the device.list action added in feat/sca-device-enrolled-event (ADR-0068).
# ---------------------------------------------------------------------------------------
test_allow_party_list_own_devices if {
	partyId := "550e8400-e29b-41d4-a716-446655440000"
	decision := rest.allow with input as {
		"principal": {"id": partyId, "type": "HUMAN", "roles": [], "attributes": {}},
		"action": "device.list",
		"resource": {"type": "device", "id": partyId},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "party-self-service"
}

# A party may not list another party's devices.
test_deny_party_list_other_party_devices if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "party-a", "type": "HUMAN", "roles": [], "attributes": {}},
		"action": "device.list",
		"resource": {"type": "device", "id": "party-b"},
	}
}

# party-self-service covers read verbs too.
test_allow_party_read_own_resource if {
	partyId := "550e8400-e29b-41d4-a716-446655440001"
	decision := rest.allow with input as {
		"principal": {"id": partyId, "type": "HUMAN", "roles": [], "attributes": {}},
		"action": "party.read",
		"resource": {"type": "party", "id": partyId},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "party-self-service"
}

# party-self-service does NOT cover mutation verbs (enroll, update, …).
test_deny_party_self_service_does_not_cover_enroll if {
	partyId := "550e8400-e29b-41d4-a716-446655440002"
	not rest.allow with input as {
		"principal": {"id": partyId, "type": "HUMAN", "roles": [], "attributes": {}},
		"action": "device.enroll",
		"resource": {"type": "device", "id": partyId},
	}
}

# ---------------------------------------------------------------------------------------
# operator-read-any: operators and admins may list/read any resource.
# ---------------------------------------------------------------------------------------
test_allow_operator_list_any_devices if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {}},
		"action": "device.list",
		"resource": {"type": "device", "id": "any-party-id"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "operator-read-any"
}

test_allow_admin_list_any_devices if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "admin-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"], "attributes": {}},
		"action": "device.list",
		"resource": {"type": "device", "id": "any-party-id"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "operator-read-any"
}

# operator-read-any does NOT cover mutation verbs.
test_deny_operator_read_any_does_not_cover_write if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {}},
		"action": "device.enroll",
		"resource": {"type": "device", "id": "any-party-id"},
	}
}

# ---------------------------------------------------------------------------------------
# four_eyes_required: money-path verbs surface a flag the handler must honour.
# Tests the augmentation surface — separate from allow/deny.
# ---------------------------------------------------------------------------------------
test_four_eyes_required_for_ledger_post if {
	rest.four_eyes_required with input as {"action": "ledger.post"}
		with data.rules as rules_real
}

test_four_eyes_required_for_sepa_transfer if {
	rest.four_eyes_required with input as {"action": "sepa-payment.transfer"}
		with data.rules as rules
}

# Non-money-path action — no four-eyes flag.
test_four_eyes_not_required_for_party_update if {
	not rest.four_eyes_required with input as {"action": "party.update"}
		with data.rules as rules_real
}

# Money-path service but non-money-path verb — no flag (only listed verbs trigger it).
test_four_eyes_not_required_for_ledger_read if {
	not rest.four_eyes_required with input as {"action": "ledger.read"}
		with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# Name normalisation (issue #419): the REAL rules.yaml lists money_path_services as module
# names (openbank-ledger-service); rest.rego must normalise them to the action scope so the
# four-eyes prefix match still fires. Without normalisation these would silently not match.
# Uses "ledger.reverse" — the actual @Authorize string in LedgerResource.kt (issue #395;
# "ledger.post" was never a real action, so a passing test here previously proved nothing
# about the fleet).
# ---------------------------------------------------------------------------------------
test_four_eyes_required_with_real_module_names if {
	rest.four_eyes_required with input as {"action": "ledger.reverse"}
		with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# money_path_action_prefixes override (issue #395): pins each overridden service's REAL
# @Authorize action against the actual source file, so a future rename that isn't matched
# by an update here goes red instead of silently disabling four-eyes again.
# ---------------------------------------------------------------------------------------
test_four_eyes_required_sepa_payment_real_action if {
	# SepaPaymentResource.kt: @Authorize(action = "sepaPayment.transitionStatus", ...)
	rest.four_eyes_required with input as {"action": "sepaPayment.transitionStatus"}
		with data.rules as rules_real
}

test_four_eyes_required_sepa_instant_real_action if {
	# SctInstResource.kt: @Authorize(action = "sctInstPayment.recall", ...)
	rest.four_eyes_required with input as {"action": "sctInstPayment.recall"}
		with data.rules as rules_real
}

test_four_eyes_required_domestic_payment_real_action if {
	# DomesticPaymentResource.kt: @Authorize(action = "domestic-payment.transitionStatus", ...)
	# (renamed from domesticPayment.transitionStatus since the #395/#396 fix landed —
	# now matches the derived scope directly, no override needed; issue #413 audit.)
	rest.four_eyes_required with input as {"action": "domestic-payment.transitionStatus"}
		with data.rules as rules_real
}

test_money_path_scopes_domestic_payment_uses_derived_name_not_stale_override if {
	"domestic-payment" in rest.money_path_scopes with data.rules as rules_real
	not "domesticPayment" in rest.money_path_scopes with data.rules as rules_real
}

test_four_eyes_required_clearing_real_action if {
	# ClearingResource.kt: @Authorize(action = "clearingBatch.settle", ...)
	rest.four_eyes_required with input as {"action": "clearingBatch.settle"}
		with data.rules as rules_real
}

test_four_eyes_required_lending_disburse_real_action if {
	# LendingResource.kt: @Authorize(action = "lending.disburse", ...). "lending" is not in
	# money_path_action_prefixes -- its real @Authorize prefix already matches the derived
	# scope (openbank-lending-service -> lending), so no override entry is needed.
	rest.four_eyes_required with input as {"action": "lending.disburse"}
		with data.rules as rules_real
}

test_four_eyes_required_lending_collateral_register_real_action if {
	# LendingResource.kt: @Authorize(action = "lending.collateralRegister", ...) -- collateral
	# registration feeds the IFRS 9 LGD adjustment (ADR-0028 follow-up, issue #621); a maker
	# registering it alone must not make it usable until a checker approves it.
	rest.four_eyes_required with input as {"action": "lending.collateralRegister"}
		with data.rules as rules_real
}

test_four_eyes_not_required_for_lending_collateral_decide if {
	# The checker-decision endpoint itself (lending.collateralDecide) is not four-eyes-gated --
	# gating the second-eye action would be circular. Mirrors lending.approve (the loan-decision
	# checker endpoint), which is likewise absent from four_eyes.verbs.
	not rest.four_eyes_required with input as {"action": "lending.collateralDecide"}
		with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# issue #1390: rules_real's four_eyes.verbs had drifted from the real rules.yaml, missing
# convert/grant/revoke/clear (added per issue #938 follow-up). None of the existing
# rules_real-driven tests exercised those four actions, so CI stayed green while the mock
# silently stopped proving those four production maker-checker gates still fire. Pins each
# against the real @Authorize action string documented alongside the verb in rules.yaml.
# ---------------------------------------------------------------------------------------
test_four_eyes_required_fx_convert_real_action if {
	# FxResource.kt: @Authorize(action = "fx.convert", ...) -- execute a currency conversion
	# at the current spot rate. Confirmed no M2M caller (fx-service's own rego).
	rest.four_eyes_required with input as {"action": "fx.convert"}
		with data.rules as rules_real
}

test_four_eyes_required_consent_grant_real_action if {
	# ConsentResource.kt: @Authorize(action = "consent.grant", ...) -- create a new
	# TPP<->customer data-access consent. Confirmed no M2M caller.
	rest.four_eyes_required with input as {"action": "consent.grant"}
		with data.rules as rules_real
}

test_four_eyes_required_consent_revoke_real_action if {
	# ConsentResource.kt: @Authorize(action = "consent.revoke", ...) -- operator-initiated
	# revocation of a customer's active consent. Confirmed no M2M caller.
	rest.four_eyes_required with input as {"action": "consent.revoke"}
		with data.rules as rules_real
}

test_four_eyes_required_sanctions_clear_real_action if {
	# SanctionsResource.kt: @Authorize(action = "sanctions.clear", ...) -- decide a
	# screening hit (CLEAR/HIT/POTENTIAL_HIT). Confirmed no M2M caller.
	rest.four_eyes_required with input as {"action": "sanctions.clear"}
		with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# party.merge (ADR-0179, issue #1984) -- gated via four_eyes.ACTIONS, not verbs. The three
# tests below are a set: the first proves the gate fires, the second proves it fires for a
# structural reason a verb addition could never supply, and the third proves the gate is
# narrow. Without the second, a reader would reasonably assume `merge` had been added to
# `verbs` and that party-service was somehow money-path; it is not, and never will be.
# ---------------------------------------------------------------------------------------
test_four_eyes_required_party_merge_real_action if {
	# PartyResource.kt: @Authorize(action = "party.merge", resource = "#id") -- retire a
	# duplicate identity into a survivor. Destructive of identity, irreversible in practice.
	rest.four_eyes_required with input as {"action": "party.merge"}
		with data.rules as rules_real
}

test_party_is_not_a_money_path_scope if {
	# The reason party.merge MUST live in four_eyes.actions: `verbs` derives its scopes from
	# money_path_services, and party-service is not on that list. If this ever flips, revisit
	# the actions entry -- but until then, no verb addition can reach party.*.
	not "party" in rest.money_path_scopes with data.rules as rules_real
}

test_four_eyes_not_required_for_other_party_actions if {
	# The gate is exact-action, so the rest of the party surface is untouched -- including
	# party.approval.decide, the checker endpoint itself. Gating that would deadlock the flow.
	not rest.four_eyes_required with input as {"action": "party.update"}
		with data.rules as rules_real

	not rest.four_eyes_required with input as {"action": "party.consent.update"}
		with data.rules as rules_real

	not rest.four_eyes_required with input as {"action": "party.approval.decide"}
		with data.rules as rules_real
}

# money_path_scopes uses the override prefix INSTEAD OF the derived name — the derived
# name never appears in any real @Authorize action for these 5 services, so keeping it
# in the set too would just be dead weight.
test_money_path_scopes_uses_override_prefix_not_derived_name if {
	"sepaPayment" in rest.money_path_scopes with data.rules as rules_real
	not "sepa-payment" in rest.money_path_scopes with data.rules as rules_real
}

# A service with no override keeps using its derived name (unaffected by the override table).
test_money_path_scopes_keeps_derived_name_when_no_override if {
	"ledger" in rest.money_path_scopes with data.rules as rules_real
}

# sca's override lists TWO real prefixes (device, scaChallenge) — neither is a casing
# variant of "sca", which never appears as an action prefix in the real service at all.
test_money_path_scopes_supports_multiple_override_prefixes if {
	"device" in rest.money_path_scopes with data.rules as rules_real
	"scaChallenge" in rest.money_path_scopes with data.rules as rules_real
	not "sca" in rest.money_path_scopes with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# End-to-end wiring (issue #395): four_eyes_required must reach the actual `allow` object
# an OpaSidecarPolicyDecisionPoint caller receives, not just the standalone rule — the
# bug this closes was that `allow` never carried an "attributes" key at all.
# ---------------------------------------------------------------------------------------
test_allow_attributes_surface_four_eyes_required if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "j-1", "attributes": {"tenant": "t-1"}},
	}
		with data.openbank.bundle as bundle
		with data.rules as rules_real

	decision.allow == true
	decision.attributes.four_eyes_required == true
}

# Sparse by design: no attributes key content when four-eyes isn't required.
test_allow_attributes_empty_when_four_eyes_not_required if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1", "attributes": {"tenant": "t-1"}},
	}
		with data.openbank.bundle as bundle
		with data.rules as rules_real

	decision.allow == true
	decision.attributes == {}
}

# ---------------------------------------------------------------------------------------
# Feature-flag flip gating (ADR-0067 / issue #419).
# ---------------------------------------------------------------------------------------
test_four_eyes_required_for_money_path_flag_flip if {
	rest.four_eyes_required with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "instant-payments-enabled"},
	}
		with data.rules as rules_real
}

test_four_eyes_not_required_for_benign_flag_flip if {
	not rest.four_eyes_required with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "ui-dark-mode"},
	}
		with data.rules as rules_real
}

# A flip that would disable a regulatory safety control is prohibited outright.
test_prohibited_disabling_sca if {
	rest.prohibited with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "sca-enforcement-disabled"},
	}
		with data.rules as rules_real
}

test_prohibited_disabling_sanctions_screening if {
	rest.prohibited with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "sanctions-screening-disabled"},
	}
		with data.rules as rules_real
}

# A benign flip is not prohibited.
test_benign_flag_flip_not_prohibited if {
	not rest.prohibited with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "instant-payments-enabled"},
	}
		with data.rules as rules_real
}

test_prohibited_disabling_aml_screening if {
	rest.prohibited with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "aml-screening-disabled"},
	}
		with data.rules as rules_real
}

test_prohibited_payment_gate_fail_open if {
	rest.prohibited with input as {
		"action": "featureflag.flip",
		"attributes": {"flag": "payment-gate-fail-open"},
	}
		with data.rules as rules_real
}

# A prohibited flag flip yields no allow reason — default-deny blocks it even without a
# dedicated deny rule (belt and braces with `prohibited`).
test_prohibited_flip_is_not_allowed if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"], "attributes": {}},
		"action": "featureflag.flip",
		"resource": {"type": "feature-flag", "id": "sca-enforcement-disabled"},
		"attributes": {"flag": "sca-enforcement-disabled"},
	}
		with data.rules as rules_real
}

# F1 defense-in-depth (review #637): an operator whose tenant matches a tenant-enriched
# resource must STILL be denied a prohibited flip — the `not prohibited` guard on the allow
# head blocks every reason, so operator-on-own-tenant cannot grant it.
test_operator_own_tenant_cannot_flip_prohibited if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "featureflag.flip",
		"resource": {"type": "feature-flag", "id": "sca-enforcement-disabled", "attributes": {"tenant": "t-1"}},
		"attributes": {"flag": "sca-enforcement-disabled"},
	}
		with data.openbank.bundle as bundle
		with data.rules as rules_real
}

# A non-prohibited money-path flip by an operator on their own tenant is still allowed
# (the guard only blocks PROHIBITED actions, not all flips) — confirms no over-blocking.
test_operator_own_tenant_may_flip_non_prohibited if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "attributes": {"tenant": "t-1"}},
		"action": "featureflag.flip",
		"resource": {"type": "feature-flag", "id": "instant-payments-enabled", "attributes": {"tenant": "t-1"}},
		"attributes": {"flag": "instant-payments-enabled"},
	}
		with data.openbank.bundle as bundle
		with data.rules as rules_real

	decision.allow == true
}

# ---------------------------------------------------------------------------------------
# edge-service-notification: the customer-edge M2M caller presents a client_credentials
# JWT that AuthorizeInterceptor classifies as HUMAN, principal.id
# "service-account-openbank-edge" (Keycloak never issues ROLE_SERVICE, and
# principalType() never emits "SERVICE" — see rest.rego). The rule matches on that exact
# identity, NOT on ROLE_OPERATOR alone — a real operator/admin also carries ROLE_OPERATOR
# and must NOT gain this rule's device.enroll reach (test_deny_operator_* below).
# ---------------------------------------------------------------------------------------
test_allow_service_notification_mark_read if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "notification.mark-read",
		"resource": {"type": "notification", "id": "n-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-notification"
}

test_allow_service_notification_list if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "notification.list",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
}

test_allow_service_device_list if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "device.list",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
}

# document.readContent — the onboarding framework agreement's PDF bytes (ADR-0169/0170).
# The verb sits outside operator-read-any's {list, read} set, so before the document.
# family was added here the edge could read a document's METADATA (document.read slipped
# through operator-read-any on its name) but never its CONTENT: the app's sign screen died
# on "getDocumentContent failed: 403" and onboarding could not complete.
test_allow_service_document_read_content if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "document.readContent",
		"resource": {"type": "document", "id": "d-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-notification"
}

# Staff must NOT reach a customer's signed agreement bytes off the back of this fix:
# operator-read-any's {list, read} verbs do not cover readContent, and this rule is pinned
# to the edge's client_credentials identity — a real ROLE_OPERATOR session is not it.
test_deny_operator_document_read_content if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "alice.operator", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "document.readContent",
		"resource": {"type": "document", "id": "d-1"},
	}
}

# signatureCeremony.recordDecision — the "Sign with biometrics" tap (ADR-0169 D3). Exactly
# the document.readContent shape one endpoint further on: the verb is outside
# operator-read-any's {list, read}, so reading the ceremony passed (signatureCeremony.read
# slipped through on its name) while signing it 403'd, leaving the sign screen stuck with
# every tap silently failing. Adding only the document. family in #1249 fixed the read leg
# and left this one denied.
test_allow_service_signature_ceremony_record_decision if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "signatureCeremony.recordDecision",
		"resource": {"type": "signatureCeremony", "id": "c-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-notification"
}

# The same containment as document.readContent: staff carrying ROLE_OPERATOR must not be
# able to record a signing decision on a customer's agreement. Signing is the customer's
# act — this rule is pinned to the edge's client_credentials identity, and a human operator
# session authenticates through a different client, so it can never match.
test_deny_operator_signature_ceremony_record_decision if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "alice.operator", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "signatureCeremony.recordDecision",
		"resource": {"type": "signatureCeremony", "id": "c-1"},
	}
}

# edge-service-consent: the customer's own PSD2 consent screen (ADR-0126). Same edge
# principal + guard as the notification/document grants — list is party-scoped by the
# path partyId the edge injects, revoke is ownership-enforced downstream.
test_allow_service_consent_list if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "consent.list",
		"resource": {"type": "party", "id": "p-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-consent"
}

test_allow_service_consent_revoke if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "consent.revoke",
		"resource": {"type": "consent", "id": "c-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-consent"
}

# edge-service-audit-customer: the app's privacy centre reads the customer's own access log
# (P2-27). The endpoint's @RolesAllowed had to include ROLE_OPERATOR — the edge's service
# account carries it and ROLE_API alone 403'd before the PDP ran — so this identity match is
# what keeps the surface narrow.
test_allow_service_audit_customer_read if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "audit.customerRead",
		"resource": {"type": "party", "id": "p-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-audit-customer"
}

# Staff carrying ROLE_OPERATOR must NOT reach the customer access log off this rule: it is
# pinned to the edge's client_credentials identity. This is the assertion that makes the
# widened @RolesAllowed safe — note `audit.customerRead` deliberately does not end in `.read`,
# so operator-read-any cannot pick it up either.
test_deny_operator_audit_customer_read if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "alice.operator", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "audit.customerRead",
		"resource": {"type": "party", "id": "p-1"},
	}
}

# The grant is one action, not the `audit.` family — the edge principal must never reach the
# auditor/compliance trail (GET /entries/{aggregateId}, /entries/by-actor/{actorId}).
test_deny_service_audit_read if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API"]},
		"action": "audit.trail.inspect",
		"resource": {"type": "party", "id": "p-1"},
	}
}

# The audit trail read is `audit.trail.inspect`, a verb OUTSIDE operator-read-any's and
# compliance-read-any's {list, read} set, so base grants it to nobody — not even a service account
# classified HUMAN that holds ROLE_OPERATOR / ROLE_COMPLIANCE. Only audit_rest_ext.rego's
# auditor-audit-oversight-read (which excludes service-account-*) permits it. If this action is
# ever renamed back to a `.read`, these go red.
test_deny_service_account_operator_audit_trail_inspect if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_API", "ROLE_OPERATOR"]},
		"action": "audit.trail.inspect",
		"resource": {"type": "aggregate", "id": "a-1"},
	}
}

test_deny_service_account_compliance_audit_trail_inspect if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"]},
		"action": "audit.trail.inspect",
		"resource": {"type": "aggregate", "id": "a-1"},
	}
}

# Least privilege: the grant is the two exact actions the app uses, NOT the consent. family
# — the edge must not be able to create/activate/validate consents on the customer's behalf.
test_deny_service_consent_create if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "consent.create",
		"resource": {"type": "consent", "id": "c-1"},
	}
}

# Staff carrying ROLE_OPERATOR must not revoke a customer's consent off this rule — it is
# pinned to the edge's client_credentials identity, and a human session is a different client.
test_deny_operator_consent_revoke if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "alice.operator", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "consent.revoke",
		"resource": {"type": "consent", "id": "c-1"},
	}
}

# The rule must NOT open other action families to the edge M2M caller (deny-by-default
# holds) — operator-read-any also does not cover a write like party.update.
test_deny_service_outside_notification_family if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "party.update",
		"resource": {"type": "party", "id": "p-1"},
	}
}

# A SERVICE-typed principal (should one ever reach OPA) gets NOTHING from this rule —
# it is intentionally HUMAN-only, matching what AuthorizeInterceptor actually emits.
test_deny_service_typed_principal_never_matches if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "SERVICE", "roles": ["ROLE_OPERATOR"]},
		"action": "notification.list",
	}
}

# ---------------------------------------------------------------------------------------
# agent-charter-allows: an AI_AGENT principal calling a REST action directly. rest.allow
# delegates to agents.allow by setting input.tool := input.action -- a charter declaring
# "query.ledger.readonly" in tools.allow (the MCP tool-tier vocabulary) must still grant a
# same-domain REST read like "ledger.list" (the @Authorize action-string vocabulary), via
# the rest_domains bridge in agents.rego. Before that bridge existed, glob_match
# ("query.ledger.readonly", "ledger.list") never matched and every AI_AGENT REST read
# 403'd the moment a service flipped OPA to enforce mode.
#
# principal.id here uses the REAL production shape: AuthorizeInterceptor.principalType()
# classifies AI_AGENT from a JWT `sub` prefixed "agent:" (its own test uses "agent:onboarding"),
# and principal.id is that sub VERBATIM, prefix included -- agents.yaml charter ids are bare
# ("ui-assistant"). agents.rego's charter lookup strips the prefix before comparing; these
# tests use the prefixed form so a regression there (e.g. someone removing the trim_prefix)
# fails here instead of only in a bare-id unit test that doesn't reflect the real JWT shape.
# ---------------------------------------------------------------------------------------
agent_charters_for_rest_bridge := {
	"agents": [
		{
			"id": "ui-assistant",
			"plane": "control",
			"tools": {
				"allow": ["query.ledger.readonly", "query.catalog.readonly", "draft.ticket"],
				"deny": ["money.*", "gh.pr.*"],
			},
		},
	],
	"tool_tiers": {"deny": ["money.transfer", "money.post.ledger", "gh.pr.merge", "gh.pr.approve", "secrets.read.raw"]},
}

test_allow_ai_agent_ledger_list_via_charter_bridge if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ui-assistant", "type": "AI_AGENT", "roles": []},
		"action": "ledger.list",
		"resource": null,
	}
		with data.openbank.bundle as bundle
		with data.agents as agent_charters_for_rest_bridge

	decision.allow == true
	decision.reason == "agent-charter-allows"
}

# REGRESSION (openbank-mcp-service, ADR-0181): the PDP OMITS `resource` from the query when it
# is null (OpaSidecarPolicyDecisionPoint.toInput), so the bridge input has NO resource key at
# all — the real production shape for the MCP server, which is the first AI_AGENT caller routed
# through rest.allow. A bare `input.resource` in the bridge was undefined here, denying the call;
# every other agent test sends an explicit `"resource": null` and so never covered this path.
test_allow_ai_agent_via_charter_bridge_without_resource_key if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ui-assistant", "type": "AI_AGENT", "roles": []},
		"action": "ledger.list",
	}
		with data.openbank.bundle as bundle
		with data.agents as agent_charters_for_rest_bridge

	decision.allow == true
	decision.reason == "agent-charter-allows"
}

# The bridge is read-only -- an AI_AGENT can never reach a write action through it.
test_deny_ai_agent_ledger_create_via_charter_bridge if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ui-assistant", "type": "AI_AGENT", "roles": []},
		"action": "ledger.create",
		"resource": null,
	}
		with data.agents as agent_charters_for_rest_bridge
}

# An AI_AGENT whose charter holds no matching tool stays denied (deny-by-default holds).
test_deny_ai_agent_without_matching_charter_tool if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:rca-investigator", "type": "AI_AGENT", "roles": []},
		"action": "ledger.list",
		"resource": null,
	}
		with data.agents as agent_charters_for_rest_bridge
}

# The fleet-wide hard-denied tier still blocks a REST action reachable via the bridge --
# rest.allow MUST delegate to agents.allow (which checks hard_denied), not to
# agents.charter_allowed alone (which doesn't). Regression coverage for that exact bug:
# hard-denying "ledger.list" here (an artificial hard-deny entry, since no real fleet entry
# collides with a read verb today) would otherwise still be granted by rest_action_allowed.
test_deny_ai_agent_hard_denied_tool_via_bridge if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ui-assistant", "type": "AI_AGENT", "roles": []},
		"action": "ledger.list",
		"resource": null,
	}
		with data.agents as {
			"agents": agent_charters_for_rest_bridge.agents,
			"tool_tiers": {"deny": ["ledger.list"]},
		}
}

# A charter's own tools.deny glob still blocks a REST action reachable via the bridge --
# same regression class as the hard-denied case above, at the charter_denied layer instead.
test_deny_ai_agent_charter_denied_tool_via_bridge if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ui-assistant", "type": "AI_AGENT", "roles": []},
		"action": "ledger.list",
		"resource": null,
	}
		with data.agents as {
			"agents": [
				{
					"id": "ui-assistant",
					"plane": "control",
					"tools": {"allow": ["query.ledger.readonly"], "deny": ["ledger.*"]},
				},
			],
			"tool_tiers": {"deny": []},
		}
}

# ---------------------------------------------------------------------------------------
# ADR-0195 step 5 (#3292): the bridge MUST forward `attributes` into agents.allow. This is
# behaviourally observable through agents.rego's skill_ok else-branch, which reads
# input.attributes.skill: a chartered run.skill arriving via the REST bridge is granted ONLY
# when the attributes map survives the bridge rewrite. The MCP endpoint's consentId rides the
# same channel ({tool, consentId}), so this test is the forwarding proof for consent-state
# gating too — without it a future consent policy would evaluate against an empty map.
# ---------------------------------------------------------------------------------------
skill_charter_for_attributes_bridge := {
	"agents": [
		{
			"id": "ledger-domain-engineer",
			"plane": "development",
			"skills": ["ship-check"],
			"tools": {"allow": ["run.skill"], "deny": []},
		},
	],
	"tool_tiers": {"deny": []},
}

test_allow_ai_agent_run_skill_via_bridge_when_attributes_forwarded if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ledger-domain-engineer", "type": "AI_AGENT", "roles": []},
		"action": "run.skill",
		"resource": null,
		"attributes": {"skill": "ship-check"},
	}
		with data.openbank.bundle as bundle
		with data.agents as skill_charter_for_attributes_bridge

	decision.allow == true
	decision.reason == "agent-charter-allows"
}

# Same call with an unchartered skill stays denied — the forwarded attributes are really the
# input skill_ok evaluates (not merely present).
test_deny_ai_agent_run_skill_via_bridge_with_unchartered_skill if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ledger-domain-engineer", "type": "AI_AGENT", "roles": []},
		"action": "run.skill",
		"resource": null,
		"attributes": {"skill": "deploy-prod"},
	}
		with data.agents as skill_charter_for_attributes_bridge
}

# A caller that sends NO attributes key must not make the bridged query undefined — the
# bridge defaults attributes to {} (same object.get pattern as resource), and skill_ok's
# else-branch then denies run.skill cleanly instead of disappearing the whole decision.
test_deny_ai_agent_run_skill_via_bridge_without_attributes_key if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "agent:ledger-domain-engineer", "type": "AI_AGENT", "roles": []},
		"action": "run.skill",
		"resource": null,
	}
		with data.agents as skill_charter_for_attributes_bridge
}

# A real operator/admin staff member (ROLE_OPERATOR, but NOT the edge's identity) must
# NOT gain this rule's reach — critically, must NOT be able to device.enroll (SCA
# WebAuthn registration is an account-takeover primitive if grantable to arbitrary staff).
# See also test_deny_operator_read_any_does_not_cover_write above for the same invariant.
test_deny_human_operator_who_is_not_the_edge if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "device.enroll",
		"resource": {"type": "device", "id": "any-party-id"},
	}
}

# A HUMAN caller with the edge's identity but somehow missing ROLE_OPERATOR is still
# irrelevant to this rule — it gates on identity, not role, and must still allow.
test_allow_edge_identity_without_explicit_operator_role_check if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": []},
		"action": "notification.list",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
}

# Current PEP ABI: a spoofed edge username and machine marker do not name the edge client.
test_deny_named_edge_machine_with_missing_client_id if {
	not rest.allow with input as {
		"principal": {"service_account": true, "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API"]},
		"action": "device.enroll",
	}
		with data.openbank.bundle as bundle
}

test_deny_named_edge_machine_with_foreign_client_id if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-interest", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API"]},
		"action": "device.enroll",
	}
		with data.openbank.bundle as bundle
}

# Old Phase-1 PEP ABI omitted service_account/client_id. Keep its exact legacy named grant
# during rollout; the rollout gate removes this branch once every caller emits the new fields.
test_allow_named_edge_machine_from_legacy_pep if {
	decision := rest.allow with input as {
		"principal": {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API"]},
		"action": "device.enroll",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "edge-service-notification"
}

# ---------------------------------------------------------------------------------------
# m2m-sanctions-screening (issue #746, found via issue #669's load benchmark): a resourceless
# M2M sanctions.create call has no other matching rule (operator-on-own-tenant requires
# input.resource; sanctions.create has none). account-service's client_credentials token
# (client "openbank-services") is the confirmed real-world caller.
# ---------------------------------------------------------------------------------------
test_allow_m2m_sanctions_create if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "sanctions.create",
		"resource": "",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "m2m-sanctions-screening"
}

# Any service-account caller works, not just openbank-services — the rule is deliberately
# not pinned to one client id (see rest.rego comment): more than one service may screen
# entities. This is the "different caller, same carve-out" counterpart to the identity-
# pinned edge-service-notification rule above.
test_allow_m2m_sanctions_create_from_a_different_service_account if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "id": "service-account-openbank-kyc", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "sanctions.create",
		"resource": "",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
}

# Deny-by-default still holds outside sanctions.create — an M2M caller does NOT gain the
# whole "sanctions." family. sanctions.clear (renamed from sanctions.review, issue #938
# follow-up) lets an operator dismiss/confirm a hit; a service self-clearing its own
# screening result would defeat the compliance control.
test_deny_m2m_sanctions_clear_not_covered if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "sanctions.clear",
		"resource": "",
	}
}

# A real human operator session (not a service-account principal) does NOT gain this rule's
# reach via ROLE_OPERATOR alone — it gates on the "service-account-" identity prefix, not
# the role, mirroring the edge-service-notification invariant above.
test_deny_human_operator_sanctions_create_via_m2m_rule if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "sanctions.create",
		"resource": "",
	}
}

# ---------------------------------------------------------------------------------------
# opsmessage.compose (ADR-0176 D4/D5): operator-initiated customer messaging. Its own action
# namespace, deliberately not notification.*, and its own four-eyes trigger, independent of
# money_path_scopes.
# ---------------------------------------------------------------------------------------
test_allow_operator_compose_message if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "opsmessage.compose",
		"resource": "",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "operator-compose-message"
}

test_allow_admin_compose_message if {
	rest.allow with input as {
		"principal": {"service_account": false, "id": "admin-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		"action": "opsmessage.compose",
		"resource": "",
	}
		with data.openbank.bundle as bundle
}

# The finding that made D4's namespace split necessary rather than merely tidy:
# service-account-openbank-edge carries ROLE_OPERATOR in the realm and is classified HUMAN
# (Keycloak client_credentials tokens never produce principal.type == SERVICE), so a rule
# gated on HUMAN + ROLE_OPERATOR alone would re-admit it. This is the regression test for
# that specific identity, not just the class of service-account ids.
test_deny_edge_service_account_compose_message if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "opsmessage.compose",
		"resource": "",
	}
}

# Any service-account caller is excluded, not only the edge identity — the rule gates on the
# id prefix, not a specific client.
test_deny_any_service_account_compose_message if {
	not rest.allow with input as {
		"principal": {"service_account": true, "id": "service-account-openbank-kyc", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "opsmessage.compose",
		"resource": "",
	}
}

# A role that is neither operator nor admin does not gain this action.
test_deny_viewer_compose_message if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "viewer-1", "type": "HUMAN", "roles": ["ROLE_VIEWER"]},
		"action": "opsmessage.compose",
		"resource": "",
	}
}

# edge-service-notification's plain notification.*/device.* prefix match does NOT extend to
# opsmessage.* — this is the namespace split (ADR-0176 D4) actually holding, not just asserted
# in a comment.
test_deny_edge_service_notification_does_not_cover_opsmessage if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": []},
		"action": "opsmessage.compose",
		"resource": "",
	}
}

# The checker-side decide action gets the identical shape.
test_allow_operator_decide_message_approval if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "operator-2", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "opsmessage.approval.decide",
		"resource": "approval-1",
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "operator-decide-message-approval"
}

test_deny_edge_service_account_decide_message_approval if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-edge", "id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "opsmessage.approval.decide",
		"resource": "approval-1",
	}
}

test_allow_operator_create_managed_notification_template if {
	decision := rest.allow with input as {
		"principal": {"id": "operator-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_OPERATOR"]},
		"action": "commstemplate.create",
		"resource": "",
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "operator-manage-notification-template"
}

test_allow_admin_publish_managed_notification_template if {
	rest.allow with input as {
		"principal": {"id": "admin-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_ADMIN"]},
		"action": "commstemplate.publish",
		"resource": "revision-1",
	}
		with data.openbank.bundle as bundle
}

# ADR-0333 D6 / ADR-0285 D6: the checker of customer copy is ROLE_COMMS_APPROVER, not an operator.
test_deny_operator_publish_managed_notification_template if {
	not rest.allow with input as {
		"principal": {"id": "operator-2", "type": "HUMAN", "service_account": false, "roles": ["ROLE_OPERATOR"]},
		"action": "commstemplate.publish",
		"resource": "revision-1",
	}
		with data.openbank.bundle as bundle
}

test_allow_comms_approver_publish_managed_notification_template if {
	decision := rest.allow with input as {
		"principal": {"id": "approver-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_COMMS_APPROVER"]},
		"action": "commstemplate.publish",
		"resource": "revision-1",
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "commstemplate-publish"
}

test_allow_comms_approver_read_but_not_create_managed_notification_template if {
	every action in {"commstemplate.read", "commstemplate.preview"} {
		rest.allowed_reasons["commstemplate-approver-read"] with input as {
			"principal": {"id": "approver-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_COMMS_APPROVER"]},
			"action": action,
		}
	}
	not rest.allow with input as {
		"principal": {"id": "approver-1", "type": "HUMAN", "service_account": false, "roles": ["ROLE_COMMS_APPROVER"]},
		"action": "commstemplate.create",
		"resource": "",
	}
		with data.openbank.bundle as bundle
}

test_deny_service_account_publish_managed_notification_template_even_with_approver_role if {
	every roles in {["ROLE_OPERATOR", "ROLE_API"], ["ROLE_COMMS_APPROVER", "ROLE_ADMIN"]} {
		not rest.allow with input as {
			"principal": {"id": "service-account-openbank-services", "type": "HUMAN", "service_account": true, "client_id": "openbank-services", "roles": roles},
			"action": "commstemplate.publish",
			"resource": "revision-1",
		}
			with data.openbank.bundle as bundle
	}
}

test_deny_edge_service_account_publish_managed_notification_template if {
	not rest.allow with input as {
		"principal": {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "commstemplate.publish",
		"resource": "revision-1",
	}
}

# four_eyes_required fires for opsmessage.compose via the NEW data.rules.four_eyes.actions
# list, not via money_path_scopes — notification-service is not and will never be in
# money_path_services, so this proves the exact-action clause is what is actually firing.
test_four_eyes_required_for_opsmessage_compose if {
	rest.four_eyes_required with input as {"action": "opsmessage.compose"}
		with data.rules as rules_real
}

# Confirms the exact-action clause is scoped, not a wildcard: an arbitrary action outside
# both four_eyes.verbs and four_eyes.actions is not flagged.
test_four_eyes_not_required_for_unrelated_action if {
	not rest.four_eyes_required with input as {"action": "notification.list"}
		with data.rules as rules_real
}

# The exact-action clause never fires against a bundle with no rules.yaml override (the
# undefined-collection case the rest.rego comment documents) — proves this is a genuinely
# additive change: a service whose bundle predates four_eyes.actions sees no behaviour change.
test_four_eyes_not_required_when_actions_key_absent if {
	not rest.four_eyes_required with input as {"action": "opsmessage.compose"}
		with data.rules as {"four_eyes": {"verbs": []}}
}

# ---------------------------------------------------------------------------------------
# ADR-0280 / #8360 — caller-aware four-eyes exemptions. device.enroll and
# scaChallenge.consume are in four_eyes.actions with their verified M2M callers exempt, so
# the HUMAN ops-console path pauses while SCA automation keeps flowing. These tests are the
# falsification: dropping the exemption map, or exempting the wrong identity, turns one of
# them red.
# ---------------------------------------------------------------------------------------

# The human operator path IS flagged — this is the whole point of the wiring.
test_four_eyes_required_for_device_enroll_human if {
	rest.four_eyes_required with input as {
		"action": "device.enroll",
		"principal": {"service_account": false, "type": "HUMAN", "id": "operator-1", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

# The verified automation caller is NOT flagged.
test_four_eyes_exempt_edge_device_enroll if {
	not rest.four_eyes_required with input as {
		"action": "device.enroll",
		"principal": {"service_account": true, "client_id": "openbank-edge", "type": "HUMAN", "id": "service-account-openbank-edge", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

# Exemptions are PER-ACTION: the shared backend client may consume challenges (delegation /
# document ceremonies) but must never inherit the edge's enrollment exemption.
test_four_eyes_not_exempt_shared_client_device_enroll if {
	rest.four_eyes_required with input as {
		"action": "device.enroll",
		"principal": {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

# scaChallenge.consume: both ceremony callers exempt, a human operator is not.
test_four_eyes_exempt_shared_client_consume if {
	not rest.four_eyes_required with input as {
		"action": "scaChallenge.consume",
		"principal": {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

test_four_eyes_required_for_consume_human if {
	rest.four_eyes_required with input as {
		"action": "scaChallenge.consume",
		"principal": {"service_account": false, "type": "HUMAN", "id": "operator-1", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

# An actions-listed action with NO exemptions entry flags every caller, service accounts
# included — the pre-ADR-0280 behaviour is the default.
test_four_eyes_actions_entry_without_exemptions_flags_all if {
	rest.four_eyes_required with input as {
		"action": "party.merge",
		"principal": {"service_account": true, "client_id": "openbank-services", "type": "HUMAN", "id": "service-account-openbank-services", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as rules_real
}

# A bundle whose rules.yaml predates the exemptions key behaves exactly as before (undefined
# collection does not fire) — additive change, no flag-day across the fleet.
test_four_eyes_exemptions_key_absent_is_backward_compatible if {
	rest.four_eyes_required with input as {
		"action": "opsmessage.compose",
		"principal": {"service_account": false, "type": "HUMAN", "id": "operator-1", "roles": ["ROLE_OPERATOR"]},
	}
		with data.rules as {"four_eyes": {"verbs": [], "actions": ["opsmessage.compose"]}}
}

# ---------------------------------------------------------------------------------------
# #15748 PR-1 — caller-aware four-eyes exemptions for the balance/consent/transaction
# enforcement rollout. rules.yaml four_eyes.exemptions gains FIVE entries (balance.credit,
# balance.debit, consent.grant, consent.revoke, transaction.reverse) so those three
# services can run AUTHZ_FOUR_EYES_ENFORCE=true without parking their verified M2M
# callers at 202. Admission bar (rules.yaml: four_eyes.exemptions): every exempt id is a
# `service-account-*` identity with an in-repo identity-scoped allow rule for exactly
# this action —
#   balance.credit/debit:    service-settlement-balance-move (settlement), service-balance-m2m (services)
#   consent.grant/revoke:    service-consent-m2m-credit (edge, credit switches),
#                            base edge-service-consent (edge, the app's consent screen),
#                            service-consent-m2m-marketing (services, marketing-comms forwarder),
#                            service-consent-psd2 (dedicated third-party consent client)
#   transaction.reverse:     service-sepa-payment-transaction-write (sepa-payment R-transaction return)
# The shared-client entries (balance.credit/debit, consent.grant/revoke for
# service-account-openbank-services) ride the scaChallenge.consume precedent: the
# identity-scoped rules are that identity's ONLY doors to these actions, every user of it
# is automated, and humans stay flagged (asserted below; the allow-rule half is proven
# against the regenerated bundle in the PR's opa eval matrix, per AZ-03 — these unit tests
# see only the flag computation, not the allow rules).
# Falsification: dropping an exemption entry, exempting the wrong identity, or widening an
# entry past its action turns one of these red.
# ---------------------------------------------------------------------------------------

# Verified-machine principal shape (AuthorizeInterceptor ABI): client_credentials tokens
# are HUMAN-classified, carry the service-account id and — worst-case realm union —
# ROLE_OPERATOR.
fe_machine(client) := {
	"service_account": true,
	"client_id": sprintf("openbank-%v", [client]),
	"type": "HUMAN",
	"id": sprintf("service-account-openbank-%v", [client]),
	"roles": ["ROLE_OPERATOR"],
}

fe_human := {"service_account": false, "type": "HUMAN", "id": "operator-1", "roles": ["ROLE_OPERATOR"]}

# --- machine callers NOT flagged, one test per action, iterating its exempt (action, id) pairs

test_four_eyes_exempt_balance_credit_machines if {
	every client in ["settlement", "services"] {
		not rest.four_eyes_required with input as {
			"action": "balance.credit",
			"principal": fe_machine(client),
		}
			with data.rules as rules_real
	}
}

test_four_eyes_exempt_balance_debit_machines if {
	every client in ["settlement", "services"] {
		not rest.four_eyes_required with input as {
			"action": "balance.debit",
			"principal": fe_machine(client),
		}
			with data.rules as rules_real
	}
}

test_four_eyes_exempt_consent_grant_machines if {
	every client in ["psd2", "edge", "services"] {
		not rest.four_eyes_required with input as {
			"action": "consent.grant",
			"principal": fe_machine(client),
		}
			with data.rules as rules_real
	}
}

test_four_eyes_exempt_consent_revoke_machines if {
	every client in ["psd2", "edge", "services"] {
		not rest.four_eyes_required with input as {
			"action": "consent.revoke",
			"principal": fe_machine(client),
		}
			with data.rules as rules_real
	}
}

test_four_eyes_exempt_transaction_reverse_sepa_payment if {
	not rest.four_eyes_required with input as {
		"action": "transaction.reverse",
		"principal": fe_machine("sepa-payment"),
	}
		with data.rules as rules_real
}

# --- humans STILL flagged, one test per action (the whole point of the rollout)

test_four_eyes_required_balance_credit_human if {
	rest.four_eyes_required with input as {"action": "balance.credit", "principal": fe_human}
		with data.rules as rules_real
}

test_four_eyes_required_balance_debit_human if {
	rest.four_eyes_required with input as {"action": "balance.debit", "principal": fe_human}
		with data.rules as rules_real
}

test_four_eyes_required_consent_grant_human if {
	rest.four_eyes_required with input as {"action": "consent.grant", "principal": fe_human}
		with data.rules as rules_real
}

test_four_eyes_required_consent_revoke_human if {
	rest.four_eyes_required with input as {"action": "consent.revoke", "principal": fe_human}
		with data.rules as rules_real
}

test_four_eyes_required_transaction_reverse_human if {
	rest.four_eyes_required with input as {"action": "transaction.reverse", "principal": fe_human}
		with data.rules as rules_real
}

# --- exemptions are per (action, id): a machine exempt on ONE action inherits nothing ---

# The shared client keeps flowing on transaction.reverse (operator-transaction-write) but
# STAYS FLAGGED there — only sepa-payment's R-transaction return path is the verified
# automation; a shared-client reversal is exactly the unverified path four-eyes must park.
test_four_eyes_transaction_reverse_not_exempt_for_shared_client if {
	rest.four_eyes_required with input as {
		"action": "transaction.reverse",
		"principal": fe_machine("services"),
	}
		with data.rules as rules_real
}

test_four_eyes_balance_credit_not_exempt_for_sepa_payment if {
	rest.four_eyes_required with input as {
		"action": "balance.credit",
		"principal": fe_machine("sepa-payment"),
	}
		with data.rules as rules_real
}

test_four_eyes_consent_grant_not_exempt_for_settlement if {
	rest.four_eyes_required with input as {
		"action": "consent.grant",
		"principal": fe_machine("settlement"),
	}
		with data.rules as rules_real
}

# --- DENY controls (base-policy level, AZ-03). The BINDING machine vetoes live in the
# service exts (balance_rest_ext.rego's edge `prohibited`; the transaction approval-queue
# prohibition added in this PR) and are proven against the REGENERATED bundle in the PR's
# opa eval matrix. What is asserted here is the weaker base half: no reason in rest.rego
# admits a viewer or the edge identity to the flagged writes, and the exemptions never
# touch allow/deny at all (they only remove the flag).

test_deny_viewer_the_newly_enforced_actions if {
	every action in {"balance.credit", "balance.debit", "consent.grant", "consent.revoke", "transaction.reverse"} {
		not rest.allow with input as {
			"principal": {"service_account": false, "id": "viewer-1", "type": "HUMAN", "roles": ["ROLE_VIEWER"]},
			"action": action,
			"resource": {"type": "x", "id": "x-1"},
		}
			with data.openbank.bundle as bundle
			with data.rules as rules_real
	}
}

test_deny_edge_balance_writes_base_level if {
	every action in {"balance.credit", "balance.debit"} {
		not rest.allow with input as {
			"principal": fe_machine("edge"),
			"action": action,
			"resource": {"type": "account", "id": "a-1"},
		}
			with data.openbank.bundle as bundle
			with data.rules as rules_real
	}
}

test_deny_edge_consent_grant_base_level if {
	# The edge reaches consent.grant ONLY through consent_rest_ext.rego's resource-scoped
	# service-consent-m2m-credit (grantee `openbank`); base rest.rego's edge-service-consent
	# is pinned to {consent.list, consent.revoke} and grants no write here.
	not rest.allow with input as {
		"principal": fe_machine("edge"),
		"action": "consent.grant",
		"resource": {"type": "consent", "id": "tpp-9"},
	}
		with data.openbank.bundle as bundle
		with data.rules as rules_real
}

# --- the checker side must never be gated by the flag it serves (circularity pin, mirrors
# test_four_eyes_not_required_for_lending_collateral_decide / party.approval.decide) ---

test_four_eyes_not_required_for_new_checker_decide_actions if {
	every action in {"balance.approval.decide", "consent.approval.decide", "transaction.approval.decide"} {
		not rest.four_eyes_required with input as {"action": action, "principal": fe_human}
			with data.rules as rules_real
	}
}

# ---------------------------------------------------------------------------------------
# The shared M2M identity may never reach a WRITE through a role-only operator reason
# (GHSA-58jq-9hq3-66jr). `service-account-openbank-services` carries ROLE_OPERATOR in the
# realm, so every `operator-<domain>-write` rule — which checks only type == HUMAN plus the
# role — admitted any backend service to any write in that domain until the `prohibited`
# guard in rest.rego.
#
# These tests are the falsification: removing that guard must turn the first one green in
# the wrong direction. The three after it are the ones that would break if the guard were
# too broad, which is the real risk of a fix at the allow head.
# ---------------------------------------------------------------------------------------

# The regression itself: a role-only write reason is the ONLY thing admitting this caller.
test_deny_shared_m2m_write_via_role_only_reason if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "e-1"},
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-ledger-write"]
		with rest.allowed_reasons as {"operator-ledger-write"}
}

# The negative prohibition intentionally keys on the claimed shared identity even when
# the positive named-client proof is incomplete. A malformed marker-bearing principal
# must not evade the role-only write denial by omitting client_id.
test_deny_shared_m2m_write_with_incomplete_named_client_proof if {
	not rest.allow with input as {
		"principal": {"service_account": true, "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "e-1"},
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-ledger-write"]
		with rest.allowed_reasons as {"operator-ledger-write"}
}

# READS must be untouched: party-service's GDPR Art. 15 aggregation calls kyc-service and
# card-issuance-service with exactly this identity and relies on operator-read-any.
test_allow_shared_m2m_read_still_works if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "card.list",
		"resource": {"type": "card", "id": "p-1"},
	}
		with data.openbank.bundle as bundle
		with rest.allowed_reasons as {"operator-read-any"}

	decision.allow == true
}

# An identity-scoped reason is the sanctioned way to grant an M2M write: it names the caller
# and enumerates the actions. One such reason is enough, even alongside a role-only one.
test_allow_shared_m2m_write_via_identity_scoped_reason if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "consent.grant",
		"resource": {"type": "consent", "id": "party-service:marketing-comms"},
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-consent-write"]
		with rest.allowed_reasons as {"operator-consent-write", "service-consent-m2m-marketing"}

	decision.allow == true
}

# A real human operator is unaffected — the guard keys on one service-account identity
# string, which no human user can hold.
test_allow_human_operator_write_unaffected if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "u-op", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "e-1"},
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-ledger-write"]
		with rest.allowed_reasons as {"operator-ledger-write"}

	decision.allow == true
}

# Role-independent: ROLE_ADMIN on the shared identity is denied exactly as ROLE_OPERATOR is.
# (An earlier version of this test claimed to prove coverage of a DIFFERENT service-account
# while reusing the same id — it demonstrated nothing about other accounts. The guard IS keyed
# solely on `service-account-openbank-services`; other service-accounts are deliberately out of
# scope, because their callers have not been enumerated.)
test_deny_shared_m2m_write_regardless_of_role if {
	not rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "e-1"},
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-ledger-write"]
		with rest.allowed_reasons as {"operator-ledger-write"}
}

# The load-bearing property of the opt-in design: a role-only write reason that is NOT in the
# register still allows. This is what keeps transaction.create working for its six verified
# callers — the first revision of this fix matched every `operator-*-write` by name and would
# have 403'd them on an AUTHZ_ENFORCE=true money path.
test_allow_role_only_write_reason_not_in_the_register if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "transaction.create",
		"resource": "",
	}
		with data.openbank.bundle as bundle
		with data.rules.shared_m2m_write_prohibition.reasons as ["operator-ledger-write"]
		with rest.allowed_reasons as {"operator-transaction-write"}

	decision.allow == true
}

# A bundle whose rules.yaml predates the key sees no behaviour change: membership over an
# undefined collection does not fire, so nothing is newly denied.
test_allow_when_the_register_key_is_absent if {
	decision := rest.allow with input as {
		"principal": {"service_account": true, "client_id": "openbank-services", "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "ledger.reverse",
		"resource": {"type": "ledger", "id": "e-1"},
	}
		with data.openbank.bundle as bundle
		with data.rules as {}
		with rest.allowed_reasons as {"operator-ledger-write"}

	decision.allow == true
}

# ADR-0224 D2: the session lifecycle grant is operator/admin-only and only reaches mcp.session.*.
test_operator_mcp_session_grants_operator if {
	rest.allowed_reasons["operator-mcp-session"] with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "mcp.session.create",
	}
}

test_operator_mcp_session_denies_a_viewer if {
	not rest.allowed_reasons["operator-mcp-session"] with input as {
		"principal": {"service_account": false, "id": "v-1", "type": "HUMAN", "roles": ["ROLE_VIEWER"]},
		"action": "mcp.session.create",
	}
}

test_operator_mcp_session_does_not_leak_to_other_domains if {
	not rest.allowed_reasons["operator-mcp-session"] with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.freeze",
	}
}

# ADR-0223 D2 phase 1 (shadow): the matrix grants a seeded read for a staff role — and the
# reason surfaces, so the retirement triage can count matrix-carried calls.
test_matrix_allows_grants_a_seeded_read if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.read",
	}
		with data.openbank.bundle as bundle
		with data.rules.authz as {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read"]}}}

	decision.allow == true
	"matrix-allows" in rest.allowed_reasons with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.read",
	}
		with data.rules.authz as {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read"]}}}
}

# An action outside the seed is NOT granted by the matrix (and by nothing else here) —
# the matrix is an exact-action gate, not a prefix one.
test_matrix_allows_does_not_grant_an_unseeded_action if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.freeze",
	}
		with data.openbank.bundle as bundle
		with data.rules.authz as {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read"]}}}
}

# #3765 / ADR-0223: the matrix is a staff grant. A service-account holding the SAME role gets
# nothing from it — neither the shared backend client nor the edge, nor any future client — while
# the human control with that role on that action is still granted.
test_matrix_allows_never_grants_a_service_account if {
	matrix := {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read", "ledger.create", "opsmessage.compose"]}}}
	every id in {"service-account-openbank-services", "service-account-openbank-edge", "service-account-openbank-newcomer"} {
		every action in {"account.read", "ledger.create", "opsmessage.compose"} {
			not rest.allowed_reasons["matrix-allows"] with input as {
				"principal": {"id": id, "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
				"action": action,
			}
				with data.rules.authz as matrix
		}
	}
	every action in {"account.read", "ledger.create", "opsmessage.compose"} {
		rest.allowed_reasons["matrix-allows"] with input as {
			"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
			"action": action,
		}
			with data.rules.authz as matrix
	}
}

# The exclusion is a PREFIX on the id, not a substring: a human whose id merely contains the
# idiom elsewhere keeps the grant.
test_matrix_allows_exclusion_is_a_prefix if {
	rest.allowed_reasons["matrix-allows"] with input as {
		"principal": {"service_account": false, "id": "ops-service-account-reviewer", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.read",
	}
		with data.rules.authz as {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read"]}}}
}

# A role absent from the matrix: the lookup is undefined, the rule does not fire, and a
# bundle whose rules.yaml predates the key sees no behaviour change.
test_matrix_allows_absent_role_and_absent_key_are_silent if {
	not rest.allowed_reasons["matrix-allows"] with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_NOPE"]},
		"action": "account.read",
	}
		with data.rules.authz as {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read"]}}}

	not rest.allowed_reasons["matrix-allows"] with input as {
		"principal": {"service_account": false, "id": "op-1", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "account.read",
	}
		with data.rules as {}
}

# ADR-0223 phase 1.5: one-level inheritance — ADMIN inherits OPERATOR's full matrix; a role
# with an empty own grant list still resolves via the parent.
test_matrix_inherits_one_level if {
	rest.allowed_reasons["matrix-allows"] with input as {
		"principal": {"service_account": false, "id": "admin-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		"action": "account.freeze",
	}
		with data.rules.authz as {"role_action_matrix": {
			"ROLE_OPERATOR": {"grant": ["account.freeze"]},
			"ROLE_ADMIN": {"grant": [], "inherits": "ROLE_OPERATOR"},
		}}
}

test_matrix_inheritance_does_not_grant_unlisted if {
	not rest.allowed_reasons["matrix-allows"] with input as {
		"principal": {"service_account": false, "id": "admin-1", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		"action": "account.close",
	}
		with data.rules.authz as {"role_action_matrix": {
			"ROLE_OPERATOR": {"grant": ["account.freeze"]},
			"ROLE_ADMIN": {"grant": [], "inherits": "ROLE_OPERATOR"},
		}}
}

# ---------------------------------------------------------------------------------------
# commstyle-publish (ADR-0285 D3/D6): a human ROLE_COMMS_APPROVER may publish; a Keycloak
# service account may not, whatever roles it holds. The rule had no test until #9705 — the
# "never granted to a service account" claim was prose, and #3765 is what an untested
# "never" looks like on a live bundle. Real rules data, so a future role_action_matrix
# grant of commstyle.publish (which matrix-allows would hand to any HUMAN, service
# accounts included) turns the deny case red instead of silently widening the grant.
# ---------------------------------------------------------------------------------------
test_commstyle_publish_allows_human_approver if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "user-9", "type": "HUMAN", "roles": ["ROLE_COMMS_APPROVER"]},
		"action": "commstyle.publish",
		"resource": {"type": "commstyle", "id": "v-1"},
	}
		with data.rules as rules_real
	decision.allow
	decision.reason == "commstyle-publish"
}

# ---------------------------------------------------------------------------------------
# catalog-publish-ir (ADR-0352 §7): a human operator may publish an IR-bearing revision (and
# four-eyes pauses it, four_eyes.actions); a Keycloak service account may not, whatever roles it
# holds; a human without an operator/admin role may not. Real rules data, so a later
# role_action_matrix grant of catalog.publish-ir turns the deny case red instead of widening.
# ---------------------------------------------------------------------------------------
test_catalog_publish_ir_allows_human_operator if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "user-7", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "catalog.publish-ir",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.rules as rules_real
	decision.allow
	decision.reason == "catalog-publish-ir"
}

test_catalog_publish_ir_denies_service_account_with_every_role if {
	not rest.allow with input as {
		"principal": {
			"service_account": true,
			"id": "service-account-openbank-services",
			"type": "HUMAN",
			"roles": ["ROLE_OPERATOR", "ROLE_ADMIN"],
		},
		"action": "catalog.publish-ir",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.rules as rules_real
}

test_catalog_publish_ir_denies_human_without_operator_role if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "user-7", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE", "CATALOG_SCOPE_READ"]},
		"action": "catalog.publish-ir",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.rules as rules_real
}

test_pension_catalog_approval_allows_role_qualified_human if {
	decision := rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["PENSION_LEGAL_APPROVER"]},
		"action": "catalog.pensionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "pension-catalog-decide-approval"
}

test_pension_catalog_approval_does_not_grant_generic_publish if {
	not rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["PENSION_LEGAL_APPROVER"]},
		"action": "catalog.publish",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_pension_catalog_approval_denies_service_account if {
	not rest.allow with input as {
		"principal": {"id": "service-account-catalog", "type": "HUMAN", "roles": ["PENSION_PRODUCT_OWNER"]},
		"action": "catalog.pensionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_pension_catalog_approval_read_requires_read_scope if {
	decision := rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_SCOPE_READ"]},
		"action": "catalog.pensionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	not rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["PENSION_LEGAL_APPROVER"]},
		"action": "catalog.pensionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_pension_catalog_human_reviewer_can_read_workspace_without_publish if {
	decision := rest.allow with input as {
		"principal": {
			"id": "named-legal-reviewer",
			"type": "HUMAN",
			"roles": ["PENSION_LEGAL_APPROVER", "CATALOG_SCOPE_READ"],
		},
		"action": "catalog.read",
		"resource": {"type": "catalog"},
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "pension-catalog-human-reviewer-read"
	not rest.allow with input as {
		"principal": {
			"id": "named-legal-reviewer",
			"type": "HUMAN",
			"roles": ["PENSION_LEGAL_APPROVER", "CATALOG_SCOPE_READ"],
		},
		"action": "catalog.publish",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_pension_catalog_human_reviewer_read_denies_machine_or_missing_role if {
	forbidden := [
		{"id": "service-account-other", "roles": ["PENSION_LEGAL_APPROVER", "CATALOG_SCOPE_READ"]},
		{"id": "named-legal-reviewer", "roles": ["PENSION_LEGAL_APPROVER"]},
		{"id": "named-operator", "roles": ["CATALOG_SCOPE_READ"]},
	]
	every candidate in forbidden {
		not rest.allow with input as {
			"principal": {"id": candidate.id, "type": "HUMAN", "roles": candidate.roles},
			"action": "catalog.read",
			"resource": {"type": "catalog"},
		}
	}
}

test_pension_catalog_named_m2m_can_read_mappings_and_approval_evidence if {
	principal := {
		"id": "service-account-openbank-pension",
		"type": "HUMAN",
		"roles": ["ROLE_API", "CATALOG_SCOPE_READ"],
	}
	listing := rest.allow with input as {
		"principal": principal,
		"action": "catalog.read",
		"resource": {"type": "catalog"},
	}
		with data.openbank.bundle as bundle
	listing.allow == true
	listing.reason == "pension-catalog-m2m-read"
	approval := rest.allow with input as {
		"principal": principal,
		"action": "catalog.pensionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
		"attributes": {
			"azp": "openbank-pension",
			"preferred_username": "service-account-openbank-pension",
			"subject": "verified-service-subject",
		},
	}
		with data.openbank.bundle as bundle
	approval.allow == true
	approval.reason == "pension-catalog-m2m-read-approval"
}

test_pension_catalog_approval_read_rejects_missing_or_wrong_verified_client_binding if {
	principal := {"id": "service-account-openbank-pension", "type": "HUMAN", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}
	base := {
		"principal": principal,
		"action": "catalog.pensionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
	not rest.allow with input as base
	not rest.allow with input as object.union(base, {"attributes": {
		"azp": "other-client",
		"preferred_username": "service-account-openbank-pension",
		"subject": "verified-service-subject",
	}})
	not rest.allow with input as object.union(base, {"attributes": {
		"azp": "openbank-pension",
		"preferred_username": "service-account-openbank-pension",
		"subject": "",
	}})
}

test_pension_catalog_m2m_grant_denies_other_identity_missing_scope_and_writes if {
	forbidden := [
		{"id": "service-account-openbank-services", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"], "action": "catalog.read"},
		{"id": "service-account-openbank-pension", "roles": ["ROLE_API"], "action": "catalog.read"},
		{"id": "service-account-openbank-pension", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"], "action": "catalog.author"},
		{"id": "service-account-openbank-pension", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"], "action": "catalog.pensionApproval.decide"},
	]
	every candidate in forbidden {
		not rest.allow with input as {
			"principal": {"id": candidate.id, "type": "HUMAN", "roles": candidate.roles},
			"action": candidate.action,
			"resource": {"type": "catalog", "id": "offering-1"},
		}
	}
}

test_commstyle_publish_denies_service_account_with_every_role if {
	not rest.allow with input as {
		"principal": {
			"service_account": true,
			"id": "service-account-openbank-services",
			"type": "HUMAN",
			"roles": ["ROLE_COMMS_APPROVER", "ROLE_OPERATOR", "ROLE_ADMIN"],
		},
		"action": "commstyle.publish",
		"resource": {"type": "commstyle", "id": "v-1"},
	}
		with data.rules as rules_real
}

test_commstyle_publish_denies_human_without_approver_role if {
	not rest.allow with input as {
		"principal": {"service_account": false, "id": "user-9", "type": "HUMAN", "roles": ["ROLE_OPERATOR", "ROLE_COMMS_EDITOR"]},
		"action": "commstyle.publish",
		"resource": {"type": "commstyle", "id": "v-1"},
	}
		with data.rules as rules_real
}

# ---------------------------------------------------------------------------------------
# Verified machine flag (input.principal.service_account, set by AuthorizeInterceptor from
# verified JWT claims). The id is a NAME claim; these hold the policy to the flag.
# ---------------------------------------------------------------------------------------
matrix_op_read := {"role_action_matrix": {"ROLE_OPERATOR": {"grant": ["account.read", "ledger.create"]}}}

# A machine whose name is NOT `service-account-*` (client_id-only token, renamed account) used
# to read as staff to every `not startswith(id, ...)` rule. With the flag it gets no staff grant.
test_machine_with_non_prefixed_id_gets_no_staff_grant if {
	machine := {"id": "batch-bot", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": true, "client_id": "openbank-batch"}
	every action in {"account.read", "ledger.create"} {
		not rest.allowed_reasons["matrix-allows"] with input as {"principal": machine, "action": action}
			with data.rules.authz as matrix_op_read
	}
	not rest.allowed_reasons["operator-mcp-session"] with input as {"principal": machine, "action": "mcp.session.issue"}
}

# Negative control for the test above: the same id with the flag false (a person) keeps it.
test_verified_human_keeps_staff_grant if {
	human := {"id": "batch-bot", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false}
	rest.allowed_reasons["matrix-allows"] with input as {"principal": human, "action": "account.read"}
		with data.rules.authz as matrix_op_read
	rest.allowed_reasons["operator-mcp-session"] with input as {"principal": human, "action": "mcp.session.issue"}
}

# A specific-client grant needs BOTH the client's name and the verified flag: a person whose
# username is `service-account-openbank-edge` does not get the edge's grants.
test_specific_client_grant_requires_the_verified_flag if {
	impostor := {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false}
	not rest.allowed_reasons["edge-service-notification"] with input as {"principal": impostor, "action": "notification.list"}

	edge := {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": true, "client_id": "openbank-edge"}
	rest.allowed_reasons["edge-service-notification"] with input as {"principal": edge, "action": "notification.list"}
}

# FAIL CLOSED: only an explicit `service_account: false` makes a person. An absent field (a PEP
# that predates it, a broken or hand-built input) is a machine: no staff grant, and no
# specific-client grant either (that needs an explicit `true`).
test_absent_service_account_field_is_never_a_person if {
	rest.principal_is_machine with input as {"principal": {"id": "alice"}}
	rest.principal_is_machine with input as {"principal": {"id": "alice", "service_account": null}}
	rest.principal_is_machine with input as {"principal": {"id": "alice", "service_account": "false"}}
	rest.principal_is_machine with input as {"principal": {"id": "alice", "service_account": true}}
	not rest.principal_is_machine with input as {"principal": {"id": "service-account-x", "service_account": false}}

	no_field := {"id": "alice", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]}
	not rest.allowed_reasons["matrix-allows"] with input as {"principal": no_field, "action": "account.read"}
		with data.rules.authz as matrix_op_read
	not rest.allowed_reasons["operator-mcp-session"] with input as {"principal": no_field, "action": "mcp.session.issue"}
}

# Rollout transition: a PEP not yet on the phase-1 libs sends no field. Named-client grants keep
# working on the legacy name (that path is unchanged from before), staff grants do not.
test_absent_field_keeps_named_client_grants_during_rollout if {
	edge_no_field := {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]}
	rest.allowed_reasons["edge-service-notification"] with input as {"principal": edge_no_field, "action": "notification.list"}

	# once the field is present it alone decides: a person with that name gets nothing
	impostor := {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false}
	not rest.allowed_reasons["edge-service-notification"] with input as {"principal": impostor, "action": "notification.list"}
}

# The transition never GRANTS a staff rule on an absent field: a machine whose id is not
# `service-account-*` and that sends no flag (a pre-phase-1 PEP) is a machine, and the
# legacy prefix stand-in in machine_grant_ok cannot reach it (it needs the prefix).
test_absent_field_non_prefixed_machine_gets_no_staff_and_no_machine_grant if {
	bot := {"id": "batch-bot", "type": "HUMAN", "roles": ["ROLE_OPERATOR", "ROLE_ADMIN"]}
	rest.principal_is_machine with input as {"principal": bot}
	not rest.machine_grant_ok with input as {"principal": bot}
	every action in {"account.read", "ledger.create"} {
		not rest.allowed_reasons["matrix-allows"] with input as {"principal": bot, "action": action}
			with data.rules.authz as matrix_op_read
	}
	not rest.allowed_reasons["operator-mcp-session"] with input as {"principal": bot, "action": "mcp.session.issue"}
	not rest.allowed_reasons["m2m-sanctions-screening"] with input as {"principal": bot, "action": "sanctions.create"}
}

# ---------------------------------------------------------------------------------------
# compliance-read-any is a STAFF grant (#3765, ADR-0223): a Keycloak service-account is
# classified HUMAN, so the rule must exclude `service-account-*` by id or any machine holding
# ROLE_COMPLIANCE reads every `*.read` fleet-wide — including reads operator-read-any withholds.
# ---------------------------------------------------------------------------------------
test_deny_service_account_compliance_generic_read if {
	not rest.allow with input as {
		"principal": {"id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
		with data.openbank.bundle as bundle
}

test_deny_any_service_account_compliance_generic_read if {
	not rest.allow with input as {
		"principal": {"id": "service-account-openbank-kyc", "type": "HUMAN", "roles": ["ROLE_API", "ROLE_COMPLIANCE"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
		with data.openbank.bundle as bundle
}

# The exact defect: the CI realm's shared account holds ROLE_OPERATOR + ROLE_COMPLIANCE.
# operator-read-any withholds an excluded read, and compliance-read-any used to hand it back.
test_deny_service_account_compliance_reopening_operator_excluded_read if {
	not rest.allow with input as {
		"principal": {"id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR", "ROLE_COMPLIANCE"]},
		"action": "x.secret.read",
		"resource": {"type": "secret", "id": "s-1"},
	}
		with data.rules.authz.operator_read_any_excluded_actions as ["x.secret.read"]
		with data.openbank.bundle as bundle
}

test_service_account_compliance_reason_absent if {
	reasons := rest.allowed_reasons with input as {
		"principal": {"id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_OPERATOR", "ROLE_COMPLIANCE", "ROLE_ADMIN"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
	not "compliance-read-any" in reasons
}

test_allow_human_compliance_generic_read if {
	decision := rest.allow with input as {
		"principal": {"id": "user-c", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "compliance-read-any"
}

test_allow_human_operator_generic_read if {
	decision := rest.allow with input as {
		"principal": {"id": "user-o", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "operator-read-any"
}

test_allow_human_admin_generic_read if {
	decision := rest.allow with input as {
		"principal": {"id": "user-a", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
		with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "operator-read-any"
}

# NOT YET CLOSED, pinned so the change is deliberate: operator-read-any still admits a
# service-account holding ROLE_OPERATOR/ROLE_ADMIN. The deployed realm gives
# service-account-openbank-edge ROLE_OPERATOR and customer-edge reads ~20 services through it,
# several with no edge-named rule — retiring this grant for machines needs that inventory first
# (ADR-0223 D2(b–c)). When it is retired, flip this to a deny.
test_operator_read_any_still_admits_service_account_pending_edge_inventory if {
	reasons := rest.allowed_reasons with input as {
		"principal": {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "x.y.read",
		"resource": {"type": "y", "id": "y-1"},
	}
	"operator-read-any" in reasons
}

# Template editing follows the verified person marker, never a username heuristic.
test_managed_template_verified_people_keep_all_editorial_actions if {
	every id in {"operator-opaque", "service-account-person"} {
		every action in {"commstemplate.create", "commstemplate.read", "commstemplate.preview"} {
			rest.allowed_reasons["operator-manage-notification-template"] with input as {
				"principal": {"id": id, "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false},
				"action": action,
			}
		}
	}
}

test_managed_template_verified_machines_have_no_editorial_grant if {
	every client in {"openbank-edge", "other-client"} {
		every id in {"opaque-machine-id", "service-account-openbank-edge"} {
			every action in {"commstemplate.create", "commstemplate.read", "commstemplate.preview", "commstemplate.publish"} {
				not rest.allowed_reasons["operator-manage-notification-template"] with input as {
					"principal": {"id": id, "type": "HUMAN", "roles": ["ROLE_OPERATOR", "ROLE_ADMIN"], "service_account": true, "client_id": client},
					"action": action,
				}
			}
		}
	}
}

test_managed_template_missing_or_invalid_person_marker_fails_closed if {
	every principal in {
		{"id": "operator-opaque", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		{"id": "operator-opaque", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": null},
		{"id": "operator-opaque", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": "false"},
	} {
		every action in {"commstemplate.create", "commstemplate.read", "commstemplate.preview", "commstemplate.publish"} {
			not rest.allowed_reasons["operator-manage-notification-template"] with input as {"principal": principal, "action": action}
		}
	}
}

# Full decisions also cover generic read grants, not just the editorial named grant.
# The actual generated rules projection is checked separately by the integration matrix.
test_managed_template_full_decisions_require_verified_staff if {
	editorial_rules := {"authz": {"operator_read_any_excluded_actions": ["tax.filing.read", "commstemplate.read"]}}
	every role in {"ROLE_OPERATOR", "ROLE_ADMIN"} {
		every id in {"opaque-id", "service-account-named"} {
			every action in {"commstemplate.create", "commstemplate.read", "commstemplate.preview"} {
				decision := rest.allow with input as {
					"principal": {"id": id, "type": "HUMAN", "roles": [role], "service_account": false},
					"action": action,
				}
					with data.rules as editorial_rules
				decision.allow == true
				not rest.allow with input as {
					"principal": {"id": id, "type": "HUMAN", "roles": [role], "service_account": true, "client_id": "other-client"},
					"action": action,
				}
					with data.rules as editorial_rules
			}
		}
	}
	every role in {"ROLE_VIEWER", "ROLE_COMPLIANCE"} {
		every action in {"commstemplate.create", "commstemplate.read", "commstemplate.preview", "commstemplate.publish"} {
			not rest.allow with input as {
				"principal": {"id": "staff-without-editorial-role", "type": "HUMAN", "roles": [role], "service_account": false},
				"action": action,
			}
				with data.rules as editorial_rules
		}
	}
}

# #13429: generic, pack-declared revision approval.
test_catalog_revision_approval_decide_requires_derived_approver_marker if {
	decision := rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_REVISION_APPROVER"]},
		"action": "catalog.revisionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.openbank.bundle as bundle

	decision.allow == true
	decision.reason == "catalog-revision-decide-approval"
	not rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_SCOPE_READ", "CATALOG_SCOPE_PUBLISH"]},
		"action": "catalog.revisionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
	not rest.allow with input as {
		"principal": {"id": "service-account-catalog", "type": "HUMAN", "roles": ["CATALOG_REVISION_APPROVER"]},
		"action": "catalog.revisionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
	not rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_REVISION_APPROVER"]},
		"action": "catalog.publish",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_catalog_revision_approval_read_requires_read_scope if {
	rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_SCOPE_READ"]},
		"action": "catalog.revisionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
		with data.openbank.bundle as bundle
	not rest.allow with input as {
		"principal": {"id": "legal-reviewer", "type": "HUMAN", "roles": ["CATALOG_REVISION_APPROVER"]},
		"action": "catalog.revisionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
	}
}

test_catalog_revision_approval_evidence_machine_reader_is_named if {
	rest.allow with input as {
		"principal": {"id": "service-account-openbank-pension", "type": "HUMAN", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]},
		"action": "catalog.revisionApproval.read",
		"resource": {"type": "catalog", "id": "offering-1"},
		"attributes": {"azp": "openbank-pension", "preferred_username": "service-account-openbank-pension", "subject": "s"},
	}
		with data.openbank.bundle as bundle
	not rest.allow with input as {
		"principal": {"id": "service-account-openbank-pension", "type": "HUMAN", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]},
		"action": "catalog.revisionApproval.decide",
		"resource": {"type": "catalog", "id": "offering-1"},
		"attributes": {"azp": "openbank-pension", "preferred_username": "service-account-openbank-pension", "subject": "s"},
	}
}

test_account_catalog_read_exact_identity_only if {
	principal := {"id": "service-account-openbank-account", "type": "HUMAN", "service_account": true, "client_id": "openbank-account", "roles": ["ROLE_API", "CATALOG_SCOPE_READ"]}
	request := {"principal": principal, "action": "catalog.read"}
	decision := rest.allow with input as request with data.openbank.bundle as bundle
	decision.allow == true
	decision.reason == "account-catalog-m2m-read"
	every action in {"catalog.publish", "catalog.publish-ir", "catalog.create", "catalog.update", "catalog.revisionApproval.read"} {
		not rest.allow.allow with input as object.union(request, {"action": action}) with data.openbank.bundle as bundle
	}
	every candidate in {
		object.union(principal, {"id": "service-account-openbank-services", "client_id": "openbank-services"}),
		object.union(principal, {"client_id": "openbank-services"}),
		object.remove(principal, ["client_id"]),
		object.remove(principal, ["service_account"]),
		object.union(principal, {"service_account": false}),
		object.union(principal, {"roles": ["ROLE_API"]}),
		object.union(principal, {"type": "AI_AGENT"}),
	} {
		not rest.allow.allow with input as {"principal": candidate, "action": "catalog.read"} with data.openbank.bundle as bundle
	}
}

# Game play is the only new edge authority; catalogue administration stays on the staff plane.
test_edge_game_authority_is_narrow if {
	edge := {"id": "service-account-openbank-edge", "type": "HUMAN", "roles": ["ROLE_API"], "service_account": true, "client_id": "openbank-edge"}
	every action in {"engagement.game.read", "engagement.game.complete"} {
		rest.allowed_reasons["edge-service-engagement"] with input as {"principal": edge, "action": action}
	}
	not rest.allowed_reasons["edge-service-engagement"] with input as {"principal": edge, "action": "engagement.gameCatalog.write"}
	not rest.allowed_reasons["edge-service-engagement"] with input as {"principal": edge, "action": "engagement.gameCatalog.read"}
}

test_game_catalog_write_requires_a_verified_human_admin if {
	every id in {"staff-admin", "service-account-named-human"} {
		decision := rest.allow with input as {
			"principal": {"id": id, "type": "HUMAN", "roles": ["ROLE_ADMIN"], "service_account": false},
			"action": "engagement.gameCatalog.write",
		}
		decision.allow == true
	}
	every principal in {
		{"id": "operator", "type": "HUMAN", "roles": ["ROLE_OPERATOR"], "service_account": false},
		{"id": "compliance", "type": "HUMAN", "roles": ["ROLE_COMPLIANCE"], "service_account": false},
		{"id": "customer", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"], "service_account": false},
		{"id": "api", "type": "HUMAN", "roles": ["ROLE_API"], "service_account": false},
		{"id": "opaque-machine", "type": "HUMAN", "roles": ["ROLE_ADMIN"], "service_account": true},
		{"id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_OPERATOR"], "service_account": true},
		{"id": "unverified", "type": "HUMAN", "roles": ["ROLE_ADMIN"]},
		{"id": "invalid-marker", "type": "HUMAN", "roles": ["ROLE_ADMIN"], "service_account": "false"},
		{"id": "agent", "type": "AI_AGENT", "roles": ["ROLE_ADMIN"], "service_account": false},
	} {
		not rest.allow with input as {"principal": principal, "action": "engagement.gameCatalog.write"}
	}
}

test_game_marketing_draft_edit_does_not_grant_publish if {
	principal := {"id": "marketing-human", "type": "HUMAN", "roles": ["ROLE_MARKETING"], "service_account": false}
	rest.allow with input as {"principal": principal, "action": "engagement.gameCatalog.writeDraft"}
	rest.allow with input as {"principal": principal, "action": "engagement.gameCatalog.read"}
	not rest.allow with input as {"principal": principal, "action": "engagement.gameCatalog.write"}
	every denied in {
		{"id": "service-account-marketing", "type": "HUMAN", "roles": ["ROLE_MARKETING"], "service_account": true},
		{"id": "customer", "type": "HUMAN", "roles": ["ROLE_CUSTOMER"], "service_account": false},
		{"id": "agent", "type": "AI_AGENT", "roles": ["ROLE_MARKETING"], "service_account": false},
	} {
		not rest.allow with input as {"principal": denied, "action": "engagement.gameCatalog.writeDraft"}
	}
}

# ADR-0383 D6 (#16848): an MCP client's own customers-realm token must never read or decide
# a payment proposal, nor may an exchanged/delegated token. Only the app session may.
mcp_proposal_input(action, attrs) := {
	"principal": {"service_account": false, "id": "party-1", "type": "HUMAN", "roles": []},
	"action": action,
	"attributes": attrs,
}

test_allow_app_session_mcp_proposal_decide_and_read if {
	every action in {"customer.mcp-proposals.decide", "customer.mcp-proposals.read"} {
		d := rest.allow with input as mcp_proposal_input(action, {"token_azp": "openbank-app", "token_act": false})
			with data.openbank.bundle as bundle
		d.allow == true
		d.reason == "customer-self-action"
	}
}

test_deny_mcp_client_token_mcp_proposal_decide_and_read if {
	every action in {"customer.mcp-proposals.decide", "customer.mcp-proposals.read"} {
		not rest.allow with input as mcp_proposal_input(action, {"token_azp": "some-mcp-client", "token_act": false})
			with data.openbank.bundle as bundle
	}
}

test_deny_exchanged_app_token_mcp_proposal_decide if {
	not rest.allow with input as mcp_proposal_input("customer.mcp-proposals.decide", {"token_azp": "openbank-app", "token_act": true})
		with data.openbank.bundle as bundle
}

test_deny_mcp_proposal_decide_without_token_attributes if {
	not rest.allow with input as mcp_proposal_input("customer.mcp-proposals.decide", {})
		with data.openbank.bundle as bundle
}

# Scope control: other customer.* actions are untouched by the prohibition.
test_allow_mcp_client_token_other_customer_action if {
	d := rest.allow with input as mcp_proposal_input("customer.accounts.read", {"token_azp": "some-mcp-client", "token_act": false})
		with data.openbank.bundle as bundle
	d.allow == true
}

# ---------------------------------------------------------------------------------------
# Staff step-up (ADR-0399, rules.yaml: step_up). catalog.publish-ir is the listed action. With
# enforce=true each must-DENY case (no acr, stale auth_time, machine principal) is refused, and a
# fresh passkey-stepup human operator is allowed. With enforce=false (shadow) the SAME inputs are
# allowed exactly as today and carry attributes.step_up_shadow_violation. Note: an enforced deny
# is an OBJECT {"allow": false, ...}, so these tests assert `decision.allow == false`, never
# `not rest.allow`.
# ---------------------------------------------------------------------------------------
step_up_rules(enforce) := {
	"enforce": enforce,
	"max_age_seconds": 300,
	"acr": "passkey-stepup",
	"actions": ["catalog.publish-ir"],
}

step_up_now := time.now_ns() / 1000000000

step_up_human(attrs) := {
	"principal": {"service_account": false, "id": "user-7", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
	"action": "catalog.publish-ir",
	"resource": {"type": "catalog", "id": "offering-1"},
	"attributes": attrs,
}

step_up_fresh := {"token_acr": "passkey-stepup", "token_auth_time": step_up_now - 10}

test_step_up_enforced_allows_fresh_passkey_human if {
	decision := rest.allow with input as step_up_human(step_up_fresh)
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == true
	decision.reason == "catalog-publish-ir"
	not decision.attributes.step_up_shadow_violation
}

test_step_up_enforced_denies_missing_acr if {
	decision := rest.allow with input as step_up_human({"token_auth_time": step_up_now - 10})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == false
	decision.reason == "step_up_required"
	decision.attributes.step_up_violation == "acr_mismatch"

	# The challenge values come from the rules data, never a Kotlin copy.
	decision.attributes.step_up_acr == "passkey-stepup"
	decision.attributes.step_up_max_age == 300
}

test_step_up_enforced_denies_password_acr if {
	decision := rest.allow with input as step_up_human({"token_acr": "1", "token_auth_time": step_up_now - 10})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == false
	decision.reason == "step_up_required"
}

test_step_up_enforced_denies_stale_auth_time if {
	decision := rest.allow with input as step_up_human({"token_acr": "passkey-stepup", "token_auth_time": step_up_now - 301})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == false
	decision.reason == "step_up_required"
	decision.attributes.step_up_violation == "auth_time_stale"
}

test_step_up_enforced_denies_missing_auth_time if {
	decision := rest.allow with input as step_up_human({"token_acr": "passkey-stepup"})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == false
	decision.reason == "step_up_required"
}

# A machine principal never satisfies step-up, even with a perfect acr. catalog-publish-ir already
# excludes machines, so no reason admits it and default deny (bare false) answers, the stronger
# outcome; the violation set still names it.
test_step_up_enforced_denies_machine_principal if {
	inp := {
		"principal": {
			"service_account": true, "client_id": "openbank-services",
			"id": "service-account-openbank-services", "type": "HUMAN",
			"roles": ["ROLE_OPERATOR", "ROLE_ADMIN"],
		},
		"action": "catalog.publish-ir",
		"resource": {"type": "catalog", "id": "offering-1"},
		"attributes": step_up_fresh,
	}
	not rest.allow.allow with input as inp
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	"machine_principal" in rest.step_up_violations with input as inp
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
}

test_step_up_shadow_allows_missing_acr_and_records_violation if {
	decision := rest.allow with input as step_up_human({"token_auth_time": step_up_now - 10})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(false)
	decision.allow == true
	decision.reason == "catalog-publish-ir"
	decision.attributes.step_up_shadow_violation == "acr_mismatch"
}

test_step_up_shadow_allows_stale_auth_time_and_records_violation if {
	decision := rest.allow with input as step_up_human({"token_acr": "passkey-stepup", "token_auth_time": step_up_now - 301})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(false)
	decision.allow == true
	decision.attributes.step_up_shadow_violation == "auth_time_stale"
}

test_step_up_shadow_allows_no_token_attributes_and_records_both if {
	decision := rest.allow with input as step_up_human({})
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(false)
	decision.allow == true
	decision.attributes.step_up_shadow_violation == "acr_mismatch,auth_time_stale"
}

test_step_up_shadow_fresh_passkey_carries_no_violation if {
	decision := rest.allow with input as step_up_human(step_up_fresh)
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(false)
	decision.allow == true
	not decision.attributes.step_up_shadow_violation
}

# Unlisted actions are untouched in either mode.
test_step_up_enforced_ignores_unlisted_action if {
	decision := rest.allow with input as {
		"principal": {"service_account": false, "id": "user-7", "type": "HUMAN", "roles": ["ROLE_OPERATOR"]},
		"action": "commstemplate.read",
		"attributes": {},
	}
		with data.rules as rules_real
		with data.rules.step_up as step_up_rules(true)
	decision.allow == true
	not decision.attributes.step_up_shadow_violation
}

# A bundle whose rules.yaml predates the key changes nothing.
test_step_up_absent_rules_key_changes_nothing if {
	decision := rest.allow with input as step_up_human({})
		with data.rules as rules_real
	decision.allow == true
	not decision.attributes.step_up_shadow_violation
}

# ---------------------------------------------------------------------------------------
# JIT admin elevation vetoes (ADR-0406, rules.yaml: admin_elevation). The legal-staff grant lives in
# the legal-process ext policy, so these exercise the shared vetoes against an allow reason that
# exists in base rest.rego: the elevation endpoints' own action is not in this package, so a
# synthetic reason is supplied with `with`. Each veto must turn an otherwise-allowed call into a deny.
# ---------------------------------------------------------------------------------------
elev_rules := {
	"elevatable_roles": ["ROLE_LEGAL_OFFICER", "ROLE_LEGAL_SUPERVISOR"],
	"read_actions": ["legal.case.inspect"],
	"write_actions": ["legal.case.create"],
	"excluded_actions": ["legal.court-notification.unmatched.read"],
}

elev_now := time.now_ns() / 1000000000

elev_human := {"service_account": false, "id": "admin-person", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_LEGAL_OFFICER"]}

elev_machine := {"service_account": true, "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_LEGAL_OFFICER"]}

elev_input(p, action, access, expires_at, roles) := {
	"principal": p,
	"action": action,
	"resource": {"type": "legal", "id": "r1"},
	"attributes": {
		"admin_elevation_id": "e-1",
		"admin_elevation_access": access,
		"admin_elevation_expires_at": expires_at,
		"admin_elevation_roles": roles,
	},
}

elev_allowed(inp) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as elev_rules
		with rest.allowed_reasons as {"synthetic-legal-grant"}
	decision.allow == true
}

test_elevation_control_live_write_is_allowed if {
	elev_allowed(elev_input(elev_human, "legal.case.create", "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
}

test_elevation_read_blocks_writes if {
	elev_allowed(elev_input(elev_human, "legal.case.inspect", "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
	not elev_allowed(elev_input(elev_human, "legal.case.create", "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
}

# The account and balance hosts must retain the same READ/WRITE boundary.
test_elevation_hosted_read_cannot_write if {
	config := object.union(elev_rules, {
		"read_actions": ["account.protected.read"],
		"write_actions": ["account.protected.propose", "balance.legal.release.request"],
	})
	hosted_elevation_allowed(elev_input(elev_human, "account.protected.read", "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"]), config)
	every action in ["account.protected.propose", "balance.legal.release.request"] {
		not hosted_elevation_allowed(elev_input(elev_human, action, "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"]), config)
		hosted_elevation_allowed(elev_input(elev_human, action, "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"]), config)
	}
}

hosted_elevation_allowed(inp, config) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as config
		with rest.allowed_reasons as {"synthetic-legal-grant"}
	decision.allow == true
}

elev_decides(inp) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as elev_rules
	decision.allow == true
}

# An ordinary ADMIN read needs no elevated role, so a READ elevation must not take it away.
test_elevation_keeps_ordinary_admin_reads if {
	every access in ["READ", "WRITE"] {
		every action in ["ledgerish.list", "ledgerish.read"] {
			elev_decides(elev_input(elev_human, action, access, elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
		}
	}
}

test_elevation_read_gives_no_unlisted_legal_read if {
	every action in ["legal.secret.read", "account.protected.history.read", "balance.legal.read"] {
		classified := object.union(elev_rules, {"write_actions": [action]})
		elev_decides_under(elev_input(elev_human, action, "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"]), classified)
		not elev_decides_under(elev_input(elev_human, action, "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"]), classified)
	}
}

elev_decides_under(inp, config) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as config
	decision.allow == true
}

# An action nobody has classified is refused under both accesses, although a role grants it.
test_elevation_unclassified_action_is_denied if {
	every access in ["READ", "WRITE"] {
		every action in ["legal.case.unclassified", "account.protected.unclassified", "legal.case.unclassified.read"] {
			inp := elev_input(elev_human, action, access, elev_now + 600, ["ROLE_LEGAL_OFFICER"])
			not elev_allowed(inp)
			decision := rest.allow with input as object.remove(inp, ["attributes"])
				with data.rules as rules_real
				with rest.allowed_reasons as {"synthetic-legal-grant"}
			decision.allow == true
		}
	}
}

# The exception for what the admin holds anyway is decided on the remaining roles: the same action
# and the same person, with and without an own role that grants it.
test_elevation_own_grant_ignores_the_elevated_role if {
	matrix := object.union(rules_real, {"admin_elevation": elev_rules, "authz": {"role_action_matrix": {
		"ROLE_LEGAL_OFFICER": {"grant": ["thing.change"]},
		"ROLE_OPERATOR": {"grant": ["thing.change"]},
	}}})
	attempt := elev_input(elev_human, "thing.change", "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"])
	by_elevated_role := rest.allowed_reasons with input as attempt with data.rules as matrix
	count(by_elevated_role) > 0
	not elev_rules_allow(attempt, matrix)
	own := object.union(attempt, {"principal": {"roles": ["ROLE_ADMIN", "ROLE_LEGAL_OFFICER", "ROLE_OPERATOR"]}})
	elev_rules_allow(own, matrix)
}

# A legal or protected-account action never counts as something the admin holds anyway, wherever the
# word stands in the name. The control is an ordinary action that differs in that word only.
test_elevation_own_grant_never_covers_legal_names if {
	every access in ["READ", "WRITE"] {
		every action in [
			"legal.secret.read",
			"account.protected.read",
			"account.protectedStatus.read",
			"account.isProtected.read",
			"account.protected-status.read",
			"account.legalHold.read",
			"account.partyLegalHold.read",
			"legalHold.read",
		] {
			person := elev_input(elev_human, action, access, elev_now + 600, ["ROLE_LEGAL_OFFICER"])
			elev_decides(object.remove(person, ["attributes"]))
			not elev_decides(person)
		}
		elev_decides(elev_input(elev_human, "account.partyStatus.read", access, elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
	}
}

# The action is listed as READ, so only the check of the list itself can refuse it.
test_elevation_invalid_write_actions_void_the_block if {
	every access in ["READ", "WRITE"] {
		attempt := elev_input(elev_human, "legal.case.inspect", access, elev_now + 600, ["ROLE_LEGAL_OFFICER"])
		elev_allowed_under(attempt, elev_rules)
		not elev_allowed_under(attempt, object.remove(elev_rules, ["write_actions"]))
		every bad in [null, [], "legal.case.create", {"legal.case.create": true}, [42], [""], ["legal.case.create", "Legal.case"], ["legal.*"]] {
			not elev_allowed_under(attempt, object.union(elev_rules, {"write_actions": bad}))
		}
	}
}

elev_allowed_under(inp, config) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as config
		with rest.allowed_reasons as {"synthetic-legal-grant"}
	decision.allow == true
}

elev_rules_allow(inp, rules) if {
	decision := rest.allow with input as inp with data.rules as rules
	decision.allow == true
}

# camelCase after the first letter of a segment is valid, so one such name cannot void the block.
test_elevation_camel_case_action_is_valid if {
	config := object.union(elev_rules, {"read_actions": ["account.protected.partyStatus"]})
	decision := rest.allow with input as elev_input(elev_human, "account.protected.partyStatus", "READ", elev_now + 600, ["ROLE_LEGAL_OFFICER"])
		with data.rules as rules_real
		with data.rules.admin_elevation as config
		with rest.allowed_reasons as {"synthetic-legal-grant"}
	decision.allow == true
	every bad in ["Account.protected.read", "account.Protected.read", "account", "account..read", "account.protected read", "account.*"] {
		not rest.admin_elevation_config_valid with data.rules.admin_elevation as object.union(elev_rules, {"read_actions": [bad]})
	}
}

# Allowed only through the elevated role: still refused, although the action is named like a read.
test_elevation_read_needs_the_grant_without_the_elevated_role if {
	compliance := {"service_account": false, "id": "admin-person", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_COMPLIANCE"]}
	rest.admin_elevation_ordinary_read with input as elev_input(compliance, "ledgerish.read", "READ", elev_now + 600, ["ROLE_COMPLIANCE"])
		with data.rules as rules_real
	not rest.admin_elevation_ordinary_read with input as elev_input(
		object.union(compliance, {"roles": ["ROLE_COMPLIANCE"]}),
		"ledgerish.read", "READ", elev_now + 600, ["ROLE_COMPLIANCE"],
	)
		with data.rules as rules_real
}

test_elevation_expired_is_denied if {
	not elev_allowed(elev_input(elev_human, "legal.case.inspect", "WRITE", elev_now - 1, ["ROLE_LEGAL_OFFICER"]))
}

test_elevation_without_expiry_is_denied if {
	inp := json.remove(elev_input(elev_human, "legal.case.inspect", "WRITE", 0, ["ROLE_LEGAL_OFFICER"]), ["attributes/admin_elevation_expires_at"])
	not elev_allowed(inp)
}

test_elevation_carrying_restricted_is_denied if {
	not elev_allowed(elev_input(elev_human, "legal.case.inspect", "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER", "legal:restricted"]))
}

test_elevation_excluded_tipping_off_action_is_denied if {
	not elev_allowed(elev_input(elev_human, "legal.court-notification.unmatched.read", "WRITE", elev_now + 600, ["ROLE_LEGAL_SUPERVISOR"]))
}

# Excluded wins over every other list and over a grant the admin holds without the elevation.
test_elevation_excluded_beats_the_other_lists if {
	both := object.union(elev_rules, {
		"read_actions": ["legal.case.inspect", "ledgerish.read"],
		"write_actions": ["legal.case.create", "ledgerish.read"],
	})
	every access in ["READ", "WRITE"] {
		attempt := elev_input(elev_human, "ledgerish.read", access, elev_now + 600, ["ROLE_LEGAL_OFFICER"])
		elev_decides_under(attempt, both)
		excluded := array.concat(elev_rules.excluded_actions, ["ledgerish.read"])
		not elev_decides_under(attempt, object.union(both, {"excluded_actions": excluded}))
	}
}

test_elevation_machine_is_denied if {
	not elev_allowed(elev_input(elev_machine, "legal.case.inspect", "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"]))
}

# ---------------------------------------------------------------------------------------
# ADR-0406 D7 restricted (tipping-off) scope. The control (flag + approval + within TTL) must ALLOW,
# and removing any one guard must DENY, so each test below is the negative case of one guard.
# ---------------------------------------------------------------------------------------
elev_restricted_rules := object.union(elev_rules, {
	"excluded_actions": array.concat(elev_rules.excluded_actions, ["legal.synthetic-case.read"]),
	"restricted": {
		"ttl_minutes": 30,
		"read_actions": ["legal.synthetic-case.read"],
	},
})

elev_human_restricted := {"service_account": false, "id": "admin-person", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_LEGAL_SUPERVISOR", "legal:restricted"]}

elev_machine_restricted := {"service_account": true, "id": "service-account-openbank-services", "type": "HUMAN", "roles": ["ROLE_ADMIN", "ROLE_LEGAL_SUPERVISOR", "legal:restricted"]}

elev_restricted_input(p, access, granted_at, approved, restricted) := json.patch(
	elev_input(p, "legal.synthetic-case.read", access, granted_at + 1800, ["ROLE_LEGAL_SUPERVISOR"]),
	[
		{"op": "add", "path": "/attributes/admin_elevation_restricted", "value": restricted},
		{"op": "add", "path": "/attributes/admin_elevation_restricted_case_id", "value": "11111111-2222-4333-8444-555555555555"},
		{"op": "add", "path": "/attributes/admin_elevation_approved", "value": approved},
		{"op": "add", "path": "/attributes/admin_elevation_granted_at", "value": granted_at},
	],
)

elev_restricted_allowed(inp) if {
	decision := rest.allow with input as inp
		with data.rules as rules_real
		with data.rules.admin_elevation as elev_restricted_rules
		with rest.allowed_reasons as {"synthetic-legal-grant"}
	decision.allow == true
}

test_restricted_control_flag_and_approval_is_allowed if {
	elev_restricted_allowed(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true))
	elev_restricted_allowed(elev_restricted_input(elev_human_restricted, "WRITE", elev_now - 60, true, true))
}

test_case_scope_denies_writes_and_cross_service_use if {
	scoped := elev_restricted_input(elev_human_restricted, "WRITE", elev_now - 60, true, true)
	elev_restricted_allowed(object.union(scoped, {"action": "legal.case.inspect"}))
	every action in ["legal.case.create", "legal.inbox.runs.inspect", "legal.court-notification.unmatched.read", "account.protected.read"] {
		not elev_restricted_allowed(object.union(scoped, {"action": action}))
	}
}

test_restricted_requires_exactly_one_case if {
	inp := elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true)
	not elev_restricted_allowed(json.remove(inp, ["attributes/admin_elevation_restricted_case_id"]))
	every bad in [null, "", "*", "not-a-case", ["11111111-2222-4333-8444-555555555555"]] {
		not elev_restricted_allowed(json.patch(inp, [{"op": "replace", "path": "/attributes/admin_elevation_restricted_case_id", "value": bad}]))
	}
}

test_restricted_without_flag_is_denied if {
	# legal roles + WRITE + approval, but no explicit restricted flag: still excluded.
	not elev_restricted_allowed(elev_restricted_input(elev_human, "WRITE", elev_now - 60, true, false))
	inp := json.remove(elev_restricted_input(elev_human, "WRITE", elev_now - 60, true, true), ["attributes/admin_elevation_restricted"])
	not elev_restricted_allowed(inp)
}

test_restricted_role_without_flag_denies_everything if {
	# legal:restricted on the principal without a live restricted scope vetoes even an ordinary read.
	not elev_restricted_allowed(elev_input(elev_human_restricted, "legal.case.inspect", "WRITE", elev_now + 600, ["ROLE_LEGAL_SUPERVISOR"]))
}

test_restricted_without_approval_is_denied if {
	not elev_restricted_allowed(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, false, true))
	inp := json.remove(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true), ["attributes/admin_elevation_approved"])
	not elev_restricted_allowed(inp)
}

test_restricted_unapproved_flag_vetoes_ordinary_actions_too if {
	inp := json.patch(
		elev_input(elev_human, "legal.case.inspect", "WRITE", elev_now + 600, ["ROLE_LEGAL_OFFICER"]),
		[{"op": "add", "path": "/attributes/admin_elevation_restricted", "value": true}],
	)
	not elev_restricted_allowed(inp)
}

test_restricted_after_30_minutes_is_denied if {
	# granted 31 min ago; even a stale expires_at in the future cannot extend it.
	inp := json.patch(
		elev_restricted_input(elev_human_restricted, "READ", elev_now - 1860, true, true),
		[{"op": "replace", "path": "/attributes/admin_elevation_expires_at", "value": elev_now + 600}],
	)
	not elev_restricted_allowed(inp)
}

test_restricted_expiry_beyond_30_minutes_is_denied if {
	inp := json.patch(
		elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true),
		[{"op": "replace", "path": "/attributes/admin_elevation_expires_at", "value": elev_now + 3600}],
	)
	not elev_restricted_allowed(inp)
}

test_restricted_ttl_data_above_ceiling_is_denied if {
	inp := elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true)
	elev_allowed_under(inp, elev_restricted_rules)
	not elev_allowed_under(inp, object.union(elev_restricted_rules, {"restricted": object.union(elev_restricted_rules.restricted, {"ttl_minutes": 120})}))
}

test_restricted_without_granted_at_is_denied if {
	inp := json.remove(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true), ["attributes/admin_elevation_granted_at"])
	not elev_restricted_allowed(inp)
}

test_restricted_machine_is_denied if {
	not elev_restricted_allowed(elev_restricted_input(elev_machine_restricted, "READ", elev_now - 60, true, true))
}

test_restricted_missing_config_is_denied if {
	not elev_allowed_under(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true), elev_rules)
}

# The scope re-opens excluded READS only. An excluded erasure stays refused whatever the list says, and
# naming it there voids the list, so even the legitimate read closes.
test_restricted_never_reopens_an_excluded_erasure if {
	read_action := "legal.synthetic-case.read"
	every erasure in ["account.protected.client-document-erase", "legal.made-up.erase", "account.made-up.shred", "account.protected.madeUpErase"] {
		excluded := array.concat(elev_restricted_rules.excluded_actions, [erasure])
		listed := object.union(elev_rules, {
			"excluded_actions": excluded,
			"restricted": {"ttl_minutes": 30, "read_actions": [read_action, erasure]},
		})
		unlisted := object.union(listed, {"restricted": {"ttl_minutes": 30, "read_actions": [read_action]}})
		every access in ["READ", "WRITE"] {
			read := elev_restricted_input(elev_human_restricted, access, elev_now - 60, true, true)
			erase := object.union(read, {"action": erasure})
			elev_allowed_under(read, unlisted)
			not elev_allowed_under(erase, unlisted)
			not elev_allowed_under(erase, listed)
			not elev_allowed_under(read, listed)
		}
	}
}

test_restricted_malformed_list_is_void if {
	read_action := "legal.synthetic-case.read"
	inp := elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true)
	every entries in [[], [read_action, "Legal.other.read"], [read_action, ".read"], {"0": read_action}, read_action] {
		not elev_allowed_under(inp, object.union(elev_rules, {"restricted": {"ttl_minutes": 30, "read_actions": entries}}))
	}
}

# A list entry opens nothing by itself: the action must also be excluded, and no other key is read.
test_restricted_list_reopens_only_excluded_reads if {
	inp := object.union(
		elev_restricted_input(elev_human_restricted, "WRITE", elev_now - 60, true, true),
		{"action": "legal.secret.read"},
	)
	stray := object.union(elev_rules, {"restricted": {"ttl_minutes": 30, "read_actions": ["legal.secret.read"]}})
	not elev_allowed_under(inp, stray)
	elev_allowed_under(inp, object.union(stray, {"excluded_actions": array.concat(elev_rules.excluded_actions, ["legal.secret.read"])}))
	other_key := object.union(elev_rules, {"restricted": {"ttl_minutes": 30, "actions": ["legal.synthetic-case.read"]}})
	not elev_allowed_under(elev_restricted_input(elev_human_restricted, "READ", elev_now - 60, true, true), other_key)
}
