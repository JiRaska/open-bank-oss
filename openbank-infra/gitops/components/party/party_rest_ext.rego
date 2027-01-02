# SPDX-License-Identifier: Apache-2.0
# Party-service REST extension (ADR-0034 Phase 5; ADR-0179 identity merge).
# Extends openbank.rest with party-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (PartyResource @Authorize):
#   party.update          — edit contact details (PATCH /{id})
#   party.consent.update  — post-onboarding marketing-consent toggle (PATCH /{id}/consent)
#   party.merge           — retire a duplicate identity into a survivor (POST /{id}/merge, ADR-0179)
#   party:resolve         — RC blind-index dedup lookup (POST /resolve) — NOTE the colon, so it is
#                           NOT matched by the `party.` prefix rule below; granted explicitly.
#
# Base rest.rego already grants operator-read-any / compliance-read-any for *.read + *.list, so
# GET /{id}, /documents, list and search ride on that unchanged.
#
# party is NOT a money_path_services scope and none of update/merge/consent.update is a
# four_eyes.verbs verb (rules.yaml), so no four-eyes flag is raised here — deliberately. Do NOT
# add four-eyes logic in this file; that is rest.rego's job.

package openbank.rest

import rego.v1

# Human operator/admin writes across the party lifecycle. `startswith(input.action, "party.")`
# covers party.update, party.consent.update and party.merge in one rule (dot-namespaced actions);
# party:resolve uses a colon and is granted separately below.
#
# KNOWN OVER-GRANT (same shape as account-service's operator-account-write): a role-only check
# also matches the M2M service accounts, which carry ROLE_OPERATOR — so this rule grants
# service-account-openbank-edge every party.* action, including party.merge, not just the narrow
# {consent.update, resolve} set enumerated below. There is no clean "is a human" signal to gate on
# (AuthorizeInterceptor classifies a client_credentials JWT as HUMAN). Resolving it means a
# distinct service realm-role, a fleet-wide change (ADR-0065-adjacent) out of scope here. This is
# precisely why AUTHZ_ENFORCE stays false (advisory) for party-service: the enforce flip must wait
# until that separation lands, so party.merge cannot actually be reached by the edge M2M identity.
allowed_reasons contains "operator-party-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	startswith(input.action, "party.")
    input.action != "party.pii.reveal"
    not startswith(input.action, "party.gdprExport.")
    not startswith(input.action, "party.mcpNativePasskeyAgeException.")
    not startswith(input.action, "party.mcpNativePasskeyAgePolicy.")
    not startswith(input.action, "party.erasure")
    input.action != "party.payer-name.disclose"
    input.action != "party.directory.lookup"
}

# GDPR Art. 17 follow-up (#15755). People only: this file's operator rule is role-only and machine
# accounts can hold ROLE_OPERATOR, so the erasure actions are excluded there and granted here.
# `inspect`, not `read`: the base policy grants every `.read` to any ROLE_OPERATOR, machines included.
allowed_reasons contains "staff-party-erasure-status" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_ADMIN", "ROLE_DPO", "ROLE_COMPLIANCE"}
    role in input.principal.roles
    input.action == "party.erasure.inspect"
}

# A released hold is what lets an irreversible erasure through.
allowed_reasons contains "compliance-party-erasure-hold" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    "ROLE_COMPLIANCE" in input.principal.roles
    input.action in {"party.erasureHold.inspect", "party.erasureHold.manage"}
}

# Full personal data has a distinct grant. The REST endpoint additionally requires a verified
# interactive staff token and persists the disclosure record before it returns data.
allowed_reasons contains "staff-party-pii-reveal" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_ADMIN", "ROLE_KYC"}
    role in input.principal.roles
    input.action == "party.pii.reveal"
}

# The complete record of a party. The endpoint additionally requires a stated purpose, a case
# reference and a second person's approval, and records the read before it returns data. The second
# person is again an administrator or the DPO; operators neither see nor decide these requests.
allowed_reasons contains "staff-party-full-record" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_ADMIN", "ROLE_DPO"}
    role in input.principal.roles
    input.action in {
        "party.gdprExport.full",
        "party.gdprExport.approval.inspect",
        "party.gdprExport.approval.decide",
    }
}

# M2M callers (verified in-repo).
#
# IMPORTANT (issue #266 fleet audit): AuthorizeInterceptor.principalType() NEVER emits "SERVICE" —
# it only ever produces ANONYMOUS/AI_AGENT/HUMAN. An M2M caller authenticates with a Keycloak
# client_credentials JWT, classified as HUMAN, and no realm client is granted ROLE_SERVICE. So a
# rule gated on `principal.type == "SERVICE"` is unreachable dead code. Identify each caller by its
# client_credentials identity: principal.id is "service-account-<clientId>". A role-only check
# (HUMAN + ROLE_OPERATOR) is NOT a safe substitute — real staff also carry ROLE_OPERATOR, which
# would over-grant these actions to any operator session.
#
#   - customer-edge (client-id "openbank-edge" -> principal.id "service-account-openbank-edge"):
#       party.create — creates the customer's individual party during onboarding
#         (OnboardingResource -> UpstreamClient.postAnonymous).
#       party.consent.update — the app's Profile-screen marketing-consent toggle is forwarded to
#         party-service through the edge's own M2M token (CustomerEdgeResource, PATCH
#         /api/v1/parties/{id}/consent).
#       party:resolve — the ADR-0072 dedup lookup during onboarding (POST /api/v1/parties/resolve).
#       party.directory.lookup — pay to a phone number (POST /api/v1/parties/directory/lookup). Only
#         the edge: operator-party-write above excludes it, and PartyResource checks the same
#         principal in code.
#
# Deliberately narrow: party.update and party.merge have NO in-repo M2M caller (party.merge is an
# operator-console-only identity-remediation action, ADR-0179; contact-detail edits by a customer
# go through the edge's own customer.* action namespace, a SEPARATE principal/action surface). Add
# a caller here only with matching evidence (a real client method + call site), never speculatively.
allowed_reasons contains "service-edge-party-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
        "party.create",
		"party.consent.update",
		"party.directory.lookup",
		"party:resolve",
	}
}

# party.create (POST /api/v1/parties) by a KYC analyst, #10486 batch 3. The endpoint has always
# admitted ROLE_KYC; operator-party-write above covers OPERATOR/ADMIN but not this persona, so
# without this rule the new @Authorize would log a "would DENY" for every KYC-created party.
allowed_reasons contains "kyc-party-create" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	"ROLE_KYC" in input.principal.roles
	input.action == "party.create"
}

# kyb-service's OWN machine principal (client `openbank-kyb`, ROLE_API only), #10486 batch 3:
#   party.create        — the entity (legal-person) party for a business onboarding case
#                         (PartyServiceGateway.createEntityParty -> POST /api/v1/parties).
#   party.mandate.grant — binds each verified representative to that entity
#                         (PartyServiceGateway.grantMandate -> POST /api/v1/parties/{id}/mandates).
# Identity-gated, never a role: ROLE_API is held by every service account. The shared
# `service-account-openbank-services` is deliberately absent. While AUTHZ_ENFORCE=false the
# enforcing half for party.create is requireNamedPartyCreateCaller in PartyCreateCallerGuard.kt
# (PartyCreateCallerGuardTest pins that the two agree).
allowed_reasons contains "service-kyb-party-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-kyb")
	input.action in {
		"party.create",
		"party.mandate.grant",
	}
}

# interest-service's OWN machine principal (client `openbank-interest`, ROLE_API only), ADR-0339 B:
#   party.amlProfile.read — the withholding policy's tax-profile resolution
#     (PartyTaxProfileProvider: account→party→AML-profile residency countries). GET /parties/{id}
#     itself carries no @Authorize and rides @RolesAllowed(ROLE_API); this rule covers the
#     profile read that does.
# Identity-gated, never a role: ROLE_API is held by every service account. The shared
# `service-account-openbank-services` is deliberately absent — interest's named client is its
# own principal, the same pattern as `service-kyb-party-m2m` above.
allowed_reasons contains "service-interest-party-m2m" if {
	input.principal.type == "HUMAN"
	input.principal.id == "service-account-openbank-interest"
	input.action == "party.amlProfile.read"
}

# tax-reporting-service's OWN machine principal (client `openbank-tax-reporting`, ROLE_API only),
# ADR-0340 B1 — the CRS/FATCA TIN boundary. The ONLY reader of
# GET /api/v1/reporting/parties/{id}/tax-facts; the route's in-code guard
# (PartyTaxReportingResource) pins this same principal, and PartyTaxReportingResourceIT keeps the
# two in lockstep. The action is deliberately NOT a read/list verb, so the generic read-any rules
# in rest.rego can never admit anyone else; this identity-gated rule is the whole grant.
allowed_reasons contains "service-tax-reporting-party-tax-facts" if {
	input.principal.type == "HUMAN"

	# Absent marker retains the legacy ABI; explicit null is not a verified marker.
	not input.principal.service_account == null
	machine_named("service-account-openbank-tax-reporting")
	input.action == "party.reporting.taxFacts"
}

# #10486 batch 8: delegation-service's PartyMandateRestClient / PartyAuthorityRestClient read a grantor's mandates and acting-for relations to decide whether a delegation may be granted. It used to reach these reads on the shared
# service-account-openbank-services principal's ROLE_OPERATOR; it now presents its own identity
# (ROLE_API only), and this rule is that principal's whole grant here: the read verbs, never a write.
allowed_reasons contains "service-delegation-mandate-read" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-delegation")
	input.action in {"party.mandate.read"}
}

allowed_reasons contains "kyb-publishes-statutory-representation" if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-kyb")
    input.action == "party.statutory-representation.publish"
}

allowed_reasons contains "delegation-inspects-statutory-representation" if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-delegation")
    input.action == "party.statutory-representation.inspect"
}


allowed_reasons contains "staff-native-passkey-age-manage" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    "ROLE_ADMIN" in input.principal.roles
    input.action in {
        "party.mcpNativePasskeyAgeException.inspect",
        "party.mcpNativePasskeyAgeException.manage",
        "party.mcpNativePasskeyAgePolicy.inspect",
        "party.mcpNativePasskeyAgePolicy.manage",
    }
}

# Exact Edge workload reads on the two effective-lease GET routes.
allowed_reasons contains "edge-native-passkey-age-effective-read" if {
    machine_named("service-account-openbank-edge")
    "ROLE_OPERATOR" in input.principal.roles
    input.action in {"party.mcpNativePasskeyAgeException.effective", "party.mcpNativePasskeyAgePolicy.effective"}
}

# #15016: psd2-service names the payer of a payment that a third party initiates. This one name read is its
# whole access to parties; PartyPayerNameResource pins the same principal.
allowed_reasons contains "psd2-payer-name" if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	machine_named("service-account-openbank-psd2")
	input.action == "party.payer-name.disclose"
}
