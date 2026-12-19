// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.customeredge.integration

import com.openbank.customeredge.contract.StubUpstreamResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private const val PA_HUMAN = "6a5b4c3d-2e1f-4a0b-9c8d-7e6f5a4b3c2d"
private const val PA_OTHER = "1f2e3d4c-5b6a-4978-8a9b-0c1d2e3f4a5b"
private const val PA_OWN_ACCOUNT = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
private const val PA_OTHER_ACCOUNT = "9e8d7c6b-5a4f-4e3d-8c2b-1a0f9e8d7c6b"
private const val PA_PATH = "/api/v1/parties/$PA_HUMAN/protection"
private const val PA_PARTY_PATH = "/api/v1/parties/$PA_HUMAN"
private const val PA_OTHER_PATH = "/api/v1/parties/$PA_OTHER/protection"

/**
 * `/customer/v1/me/protected-account` over real HTTP with account-service on a loopback stub.
 * The claims are about the party binding (only the token's party is ever asked about, whatever the
 * client sends), about never answering NONE for an unknown truth, and about IDOR: another customer's protected account answers 404 even though it
 * IS protected upstream — the edge never asks about that customer at all.
 */
@QuarkusTest
@QuarkusTestResource(StubUpstreamResource::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "customer:$PA_HUMAN", roles = ["ROLE_CUSTOMER"])
@OidcSecurity(
    claims = [
        Claim(key = "party_id", value = PA_HUMAN),
        Claim(key = "sub", value = "kc-user"),
        Claim(key = "azp", value = "openbank-app"),
        Claim(key = "aud", value = "openbank-edge"),
    ],
)
class CustomerProtectedAccountIT {

    @BeforeEach
    fun reset() {
        StubUpstreamResource.reset()
        StubUpstreamResource.stub(PA_PARTY_PATH, body = """{"id":"$PA_HUMAN","status":"ACTIVE"}""")
        StubUpstreamResource.stub(
            PA_PATH,
            body = """{"protected":true,"requestId":"r-1","status":"ESTABLISHED",
                "designatedAccountId":"$PA_OWN_ACCOUNT","designatedAt":"2026-12-01",
                "protectedAmount":"23000.00","remaining":"9000.00","approvedBy":"staff-x"}""",
        )
        StubUpstreamResource.stub(
            PA_OTHER_PATH,
            body = """{"protected":true,"status":"ESTABLISHED","designatedAccountId":"$PA_OTHER_ACCOUNT"}""",
        )
    }

    @Test
    fun `the caller sees their own status, projected - a partyId query is ignored`() {
        Given {
            queryParam("partyId", PA_OTHER)
        } When { get("/customer/v1/me/protected-account") } Then {
            statusCode(200)
            header("Cache-Control", "no-store")
            body("protected", equalTo(true))
            body("designatedAccountId", equalTo(PA_OWN_ACCOUNT))
            body("remaining", equalTo("9000.00"))
            body(not(containsString("staff-x")))
            body(not(containsString("requestId")))
        }
        assertThat(StubUpstreamResource.requests(PA_PATH)).hasSize(1)
        assertThat(StubUpstreamResource.requests(PA_OTHER_PATH)).isEmpty()
    }

    @Test
    fun `own designated account answers 200`() {
        When { get("/customer/v1/me/protected-account/accounts/$PA_OWN_ACCOUNT") } Then {
            statusCode(200)
            header("Cache-Control", "no-store")
            body("status", equalTo("ACTIVE"))
        }
    }

    @Test
    fun `IDOR - another customer's protected account is 404 and that customer is never looked up`() {
        When {
            get("/customer/v1/me/protected-account/accounts/$PA_OTHER_ACCOUNT")
        } Then {
            statusCode(404)
            header("Cache-Control", "no-store")
            body(not(containsString(PA_OTHER_ACCOUNT)))
        }
        assertThat(StubUpstreamResource.requests(PA_OTHER_PATH)).isEmpty()
    }

    @Test
    fun `inconsistent established response is unavailable for both customer views`() {
        StubUpstreamResource.stub(
            PA_PATH,
            body = """{"protected":false,"status":"ESTABLISHED","designatedAccountId":"$PA_OWN_ACCOUNT"}""",
        )

        listOf("", "/accounts/$PA_OWN_ACCOUNT").forEach { path ->
            When { get("/customer/v1/me/protected-account$path") } Then {
                statusCode(502)
                header("Cache-Control", "no-store")
                body("error", equalTo("upstream unavailable"))
                body(not(containsString(PA_OWN_ACCOUNT)))
            }
        }
        assertThat(StubUpstreamResource.requests(PA_PATH)).hasSize(2)
        assertThat(StubUpstreamResource.requests(PA_OTHER_PATH)).isEmpty()
    }

    @Test
    fun `upstream failure answers a non-cacheable 502`() {
        StubUpstreamResource.stub(PA_PATH, status = 503, body = """{"error":"unavailable"}""")

        When { get("/customer/v1/me/protected-account") } Then {
            statusCode(502)
            header("Cache-Control", "no-store")
            body("error", equalTo("upstream unavailable"))
        }
    }

    @Test
    fun `acting for someone is refused and nothing is looked up`() {
        listOf("", "/accounts/$PA_OWN_ACCOUNT").forEach { path ->
            Given { header("X-Acting-For", PA_OTHER) } When { get("/customer/v1/me/protected-account$path") } Then {
                statusCode(403)
                body(not(containsString(PA_OWN_ACCOUNT)))
            }
        }
        assertThat(StubUpstreamResource.requests(PA_PATH)).isEmpty()
        assertThat(StubUpstreamResource.requests(PA_OTHER_PATH)).isEmpty()
    }

    @Test
    @OidcSecurity(
        claims = [
            Claim(key = "party_id", value = PA_HUMAN),
            Claim(key = "sub", value = "kc-user"),
            Claim(key = "azp", value = "mcp-hosted-reference"),
            Claim(key = "aud", value = "openbank-edge"),
        ],
    )
    fun `a third-party client is refused and nothing is looked up`() {
        When { get("/customer/v1/me/protected-account") } Then { statusCode(403) }
        assertThat(StubUpstreamResource.requests(PA_PATH)).isEmpty()
    }

    @Test
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = PA_HUMAN),
            Claim(key = "azp", value = "openbank-app"),
            Claim(key = "aud", value = "openbank-edge"),
        ],
    )
    fun `a token without party_id is refused even when its subject is a party UUID`() {
        When { get("/customer/v1/me/protected-account") } Then { statusCode(403) }
        assertThat(StubUpstreamResource.requests(PA_PATH)).isEmpty()
    }

    @Test
    @TestSecurity(user = "operator-1", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(key = "party_id", value = PA_HUMAN),
            Claim(key = "sub", value = "kc-user"),
            Claim(key = "azp", value = "openbank-app"),
            Claim(key = "aud", value = "openbank-edge"),
        ],
    )
    fun `staff are refused on both routes and nothing is looked up`() {
        // Otherwise a valid app session: only the missing customer role can refuse this.
        listOf("", "/accounts/$PA_OWN_ACCOUNT").forEach { path ->
            When { get("/customer/v1/me/protected-account$path") } Then { statusCode(403) }
        }
        assertThat(StubUpstreamResource.requests(PA_PATH)).isEmpty()
    }

    @Test
    fun `only account-service's own unknown-party answer reads as NONE`() {
        StubUpstreamResource.stub(PA_PATH, status = 404, body = """{"code":"PROTECTION_PARTY_NOT_FOUND"}""")
        When { get("/customer/v1/me/protected-account") } Then {
            statusCode(200)
            body("status", equalTo("NONE"))
        }

        StubUpstreamResource.stub(PA_PATH, status = 404, body = """{"code":"NOT_FOUND"}""")
        When { get("/customer/v1/me/protected-account") } Then { statusCode(502) }
    }
}
