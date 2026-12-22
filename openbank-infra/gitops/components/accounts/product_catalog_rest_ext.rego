# SPDX-License-Identifier: Apache-2.0
# Product-catalog REST extension (ADR-0034, issue #12823).
# Extends openbank.rest with product-catalog allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (ProductCatalogResource, FeesResource, GenericCatalogResource,
# CatalogEventCursorResource, PensionRevisionApprovalResource):
#   catalog.read / catalog.list   — product, fee, offering and revision reads
#   catalog.create / catalog.update / catalog.author — maker-side authoring
#   catalog.publish               — checker publishes an approved revision
#   catalog.pensionApproval.*     — granted by base rest.rego (pension-catalog-* reasons)
#
# These reasons mirror the endpoints' @RolesAllowed sets, which remain the outer gate and are
# narrower per endpoint (e.g. GenericCatalogResource reads admit no ROLE_API). Maker/checker
# separation is enforced by the service itself and never depends on this policy.
#
# Base rest.rego already grants operator-read-any for *.read / *.list (ROLE_OPERATOR, ROLE_ADMIN).

package openbank.rest

import rego.v1

# Passport-grant reads (GET list, GET by id, POST simulate) carry their own actions so a caller can
# be granted them without the whole catalog read surface (least privilege for mcp-service). Every
# existing grant on catalog.read / catalog.list extends to its passport counterpart, so no current
# caller loses access (catalog_read_equiv in rest.rego does the same for the exact-match grants).
catalog_read_actions := {"catalog.read", "catalog.list", "catalog.passportGrant.read", "catalog.passportGrant.list"}

passport_grant_read_actions := {"catalog.passportGrant.list", "catalog.passportGrant.read"}

catalog_author_actions := {"catalog.create", "catalog.update", "catalog.author"}

# ROLE_VIEWER is the read-only human staff role ProductCatalogResource / FeesResource admit.
# ROLE_API alone is deliberately insufficient: the same catalog.read action also protects
# generic offerings, so a blanket API grant would bypass main's named pension caller +
# CATALOG_SCOPE_READ boundary. API clients need an existing named, scoped grant instead.
allowed_reasons contains "catalog-read-staff-viewer" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	input.action in catalog_read_actions
	"ROLE_VIEWER" in input.principal.roles
}

# The synthetic catalog-read journey holds only the catalog:read scope (CATALOG_SCOPE_READ).
# The scope alone is deliberately not a general grant (see the pension-catalog-* reasons), so
# only this named caller is admitted on it. Its client issues the profile scope, so the token
# carries preferred_username and principal.id resolves to the service-account name.
allowed_reasons contains "catalog-read-synthetic-journey" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-synthetic-catalog-read")

	# Only an absent legacy marker may fall back to the name; explicit null is malformed.
	not input.principal.service_account == null
	"CATALOG_SCOPE_READ" in input.principal.roles
	input.action in catalog_read_actions
}

# ADR-0341 — pension-fund-service's own machine identity (client `openbank-pension-fund`, no realm
# role, the narrow `catalog:read` scope product-catalog maps to CATALOG_SCOPE_READ) reads ONE
# immutable published revision by id (GET /api/v2/revisions/{id}) to pin a new fund's management
# fee. That is action catalog.read - nothing here reaches catalog.author, catalog.publish or the
# approval decisions. The scope alone is insufficient for OPA: only this named caller may use it.
allowed_reasons contains "service-pension-fund-catalog-read" if {
	input.principal.type == "HUMAN"

	# This new client uses the current PEP: absent/null markers are not identity proof.
	input.principal.service_account == true
	machine_named("service-account-openbank-pension-fund")
	"CATALOG_SCOPE_READ" in input.principal.roles
	input.action in catalog_read_equiv
}

# Authoring and publishing are staff actions. A service-account that happens to carry
# ROLE_OPERATOR (the edge client does in the deployed realm) is never a catalog author.
allowed_reasons contains "operator-catalog-author-write" if {
	catalog_staff
	input.action in catalog_author_actions
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "CATALOG_SCOPE_AUTHOR"}
	role in input.principal.roles
}

allowed_reasons contains "operator-catalog-publish-write" if {
	catalog_staff
	input.action == "catalog.publish"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "CATALOG_SCOPE_PUBLISH"}
	role in input.principal.roles
}

# The handler requires the verified Admin UI JWT and matches its derived authority to the exact
# revision's pack policy. These authorities carry no catalog authoring or publishing grant.
allowed_reasons contains "fincrime-catalog-shadow-review" if {
    catalog_staff
    input.action == "catalog.revisionApproval.decide"
    some authority in {"FINCRIME_AML_APPROVER", "FINCRIME_FRAUD_APPROVER"}
    authority in input.principal.roles
}

catalog_staff if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	not startswith(input.principal.id, "agent:")
}

# Named service readers of the published catalog (would-DENY triage, 2026-11-04). These four
# services read product configuration or published revisions and used to ride the shared
# openbank-services principal, which ROLE_API alone deliberately does not admit (see
# catalog-read-staff-viewer above). Each now authenticates as its OWN Keycloak client carrying the
# catalog:read scope; only that named identity, holding both ROLE_API and CATALOG_SCOPE_READ, is
# admitted, and only on catalog.read. catalog.list and every write stay closed to them.
#   card-issuance: ProductCatalogClient.getByCode   (GET /api/v1/products/by-code/{code})
#   document:      ProductCatalogClient.getById     (GET /api/v1/products/{id})
#   billing:       published revision               (GET /api/v2/legacy-products/{productId}/published-revision)
#   lending:       published loan revision          (GET /api/v2/products/{offeringId})
catalog_named_service_readers := {
	"service-account-openbank-card-issuance",
	"service-account-openbank-document",
	"service-account-openbank-billing",
	"service-account-openbank-lending",
}

# ADR-0341: Interest polls Catalog events and rereads the published revision and its offering.
# Keep the existing named Interest grant on catalog.read alone; it has no passport or write use.
allowed_reasons contains "service-interest-catalog-read" if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-interest")
    "ROLE_API" in input.principal.roles
    "CATALOG_SCOPE_READ" in input.principal.roles
    input.action == "catalog.read"
}

# ADR-0383 U7 markets.* MCP read tools. mcp-service reads passport grants (list, get) and dry-runs
# admission (POST /api/v2/passport-grants/simulate, action catalog.read; it writes nothing) as its
# OWN m2m client openbank-mcp, over the catalog's mTLS 8443 listener. Named by identity, never by
# principal type; it needs both ROLE_API and the catalog:read scope, and gets the passport-grant
# read actions only - never catalog.read / catalog.list, so products, fees, offerings and revisions
# stay closed to it, as does every author, publish and approval action.
allowed_reasons contains "service-mcp-catalog-read" if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	machine_named("service-account-openbank-mcp")
	"ROLE_API" in input.principal.roles
	"CATALOG_SCOPE_READ" in input.principal.roles
	input.action in passport_grant_read_actions
}

allowed_reasons contains "service-named-catalog-read" if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	some name in catalog_named_service_readers
	machine_named(name)
	"ROLE_API" in input.principal.roles
	"CATALOG_SCOPE_READ" in input.principal.roles
	input.action in catalog_read_equiv
}
