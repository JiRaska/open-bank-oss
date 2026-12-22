// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.infrastructure.security.CatalogScopeIdentityAugmentor
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Test

@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products_scope")],
    restrictToAnnotatedClass = true,
)
class CatalogScopeAuthorizationTest {
    @Test
    @TestSecurity(
        user = "pension-legal",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(claims = [Claim(key = "scope", value = "openid")])
    fun pensionLegalRealmRoleWithoutApprovalScopeCannotApprove() {
        val base = "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
            "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals"
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/PRODUCT_OWNER").then().statusCode(403)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/LEGAL_COUNSEL").then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "pension-legal",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "pension:legal-approve"),
            Claim(key = "azp", value = "openbank-admin-ui"),
        ],
    )
    fun pensionLegalRoleAndScopeAllowOnlyLegalApproval() {
        val base = "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
            "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals"
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/PRODUCT_OWNER").then().statusCode(403)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/LEGAL_COUNSEL").then().statusCode(404)
    }

    @Test
    @TestSecurity(
        user = "pension-unverified-internal-role",
        roles = ["PENSION_LEGAL_APPROVER"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(claims = [Claim(key = "scope", value = "pension:legal-approve")])
    fun rawInternalRoleWithoutNamedRealmAssignmentCannotApprove() {
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post(
                "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                    "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals/LEGAL_COUNSEL",
            ).then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "pension-legal",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "pension:legal-approve"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "legal-test-subject"),
            Claim(key = "preferred_username", value = "pension-legal"),
        ],
    )
    fun namedHumanLegalRoleAndScopeDeriveCatalogRead() {
        given().get("/api/v2/offerings").then().statusCode(200)
        given().get(
            "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals",
        ).then().statusCode(404)
    }

    @Test
    @TestSecurity(user = "pension-scope-only", augmentors = [CatalogScopeIdentityAugmentor::class])
    @OidcSecurity(claims = [Claim(key = "scope", value = "pension:legal-approve")])
    fun approvalScopeWithoutRealmRoleCannotDecide() {
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post(
                "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                    "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals/LEGAL_COUNSEL",
            ).then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "service-account-other",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(claims = [Claim(key = "scope", value = "openid")])
    fun machineWithAccidentallyAssignedReviewerRoleCannotReadOrDecide() {
        given().get("/api/v2/offerings").then().statusCode(403)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post(
                "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                    "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals/LEGAL_COUNSEL",
            ).then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "human-alias",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "pension:legal-approve"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "service-account-openbank-other"),
            Claim(key = "upn", value = "human-alias"),
        ],
    )
    fun machineUsernameCannotBeMaskedByHumanDisplayName() {
        val base = "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
            "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals"
        given().get(base).then().statusCode(403)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/LEGAL_COUNSEL").then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "legal-reviewer",
        roles = ["ROLE_PENSION_LEGAL_COUNSEL"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "pension:legal-approve"),
            Claim(key = "azp", value = "unrelated-client"),
            Claim(key = "preferred_username", value = "legal-reviewer"),
            Claim(key = "sub", value = "legal-reviewer-subject"),
        ],
    )
    fun nonAdminClientCannotReadOrApproveDespiteHumanRoleAndScope() {
        val base = "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
            "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals"
        given().get("/api/v2/offerings").then().statusCode(403)
        given().get(base).then().statusCode(403)
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body("""{"reason":"review"}""")
            .post("$base/LEGAL_COUNSEL").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "pension-catalog-reader", augmentors = [CatalogScopeIdentityAugmentor::class])
    @OidcSecurity(claims = [Claim(key = "scope", value = "catalog:read")])
    fun readScopeAllowsV2ReadsButNotAuthoring() {
        given().get("/api/v2/offerings").then().statusCode(200)
        given().get("/api/v2/products/00000000-0000-0000-0000-000000000001")
            .then().statusCode(404)
        given().get(
            "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals",
        ).then().statusCode(403)
        given().contentType("application/json")
            .body(
                """
                {"code":"PENSION_READ_ONLY","schemaRef":{
                    "id":"org.openbank.insurance.term-life","version":1}}
                """.trimIndent(),
            )
            .post("/api/v2/specifications").then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "service-account-openbank-pension",
        roles = ["ROLE_API"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "catalog:read"),
            Claim(key = "azp", value = "openbank-pension"),
            Claim(key = "sub", value = "pension-test-subject"),
            Claim(key = "preferred_username", value = "service-account-openbank-pension"),
        ],
    )
    fun pensionM2mScopePassesTheThreeCatalogReadRoleChecksOnly() {
        given().get("/api/v2/offerings").then().statusCode(200)
        given().get("/api/v2/products/00000000-0000-0000-0000-000000000001")
            .then().statusCode(404)
        given().get(
            "/api/v2/offerings/00000000-0000-0000-0000-000000000001" +
                "/revisions/00000000-0000-0000-0000-000000000002/pension-approvals",
        ).then().statusCode(404)
        given().contentType("application/json")
            .body("""{"code":"PENSION_M2M_DENIED","schemaRef":{"id":"org.openbank.insurance.term-life","version":1}}""")
            .post("/api/v2/specifications").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-pension", augmentors = [CatalogScopeIdentityAugmentor::class])
    @OidcSecurity(claims = [Claim(key = "scope", value = "openid")])
    fun pensionM2mWithoutCatalogReadScopeCannotListOfferings() {
        given().get("/api/v2/offerings").then().statusCode(403)
    }

    @Test
    @TestSecurity(
        user = "service-account-openbank-interest",
        roles = ["ROLE_API"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "openid profile catalog:read"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "sub", value = "interest-test-subject"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun interestM2mWithCatalogReadScopeCanReadTheEventCursor() {
        given().queryParam("limit", 1).get("/api/v2/events").then().statusCode(200)
    }

    @Test
    @TestSecurity(
        user = "service-account-openbank-interest",
        roles = ["ROLE_API"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "openid profile"),
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "sub", value = "interest-test-subject"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
        ],
    )
    fun interestM2mWithoutCatalogReadScopeCannotReadTheEventCursor() {
        given().queryParam("limit", 1).get("/api/v2/events").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "external-catalog-author", augmentors = [CatalogScopeIdentityAugmentor::class])
    @OidcSecurity(claims = [Claim(key = "scope", value = "catalog:read catalog:author")])
    fun authorizesProviderNeutralOidcScopesWithoutOpenBankRoles() {
        given().get("/api/v2/product-types").then().statusCode(200)
        given().contentType("application/json")
            .body(
                """
                {"code":"INS_SCOPE_AUTH","schemaRef":{
                    "id":"org.openbank.insurance.term-life","version":1}}
                """.trimIndent(),
            )
            .post("/api/v2/specifications").then().statusCode(201)
    }
}
