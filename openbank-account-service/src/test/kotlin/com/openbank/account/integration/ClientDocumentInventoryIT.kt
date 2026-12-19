// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/** The metadata list an eraser picks from, and the hand-over without a file that the UI sends by default. */
@QuarkusTest
@TestProfile(ProtectedAccountStatusIT.Profile::class)
class ClientDocumentInventoryIT {
    @Inject
    lateinit var dataSource: DataSource

    private val db get() = ProtectedAccountDb(dataSource)

    private fun seedRequest() = db.seedPending(UUID.randomUUID(), LocalDate.now(ZoneId.of("Europe/Prague")))

    private fun path(request: UUID) = "${ProtectedAccountApiIT.PATH}/$request/client-documents"

    private fun post(path: String, body: Map<String, String>) =
        given().header("Idempotency-Key", UUID.randomUUID().toString()).contentType(ContentType.JSON).body(body)
            .post(path).then()

    private fun list(request: UUID): List<Map<String, Any?>> =
        given().get(path(request)).then().statusCode(200).header("Cache-Control", "no-store")
            .extract().jsonPath().getList("")

    @Test
    @TestSecurity(user = "dpo", roles = ["ROLE_COMPLIANCE", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo"),
            Claim(key = "sub", value = "dpo"),
        ],
    )
    fun `a hand-over without a file is stored, listed without its reference, and erased`() {
        val request = seedRequest()
        assertThat(list(request)).isEmpty()
        val other = seedRequest()
        post(path(other), mapOf("kind" to "OTHER", "reference" to "other request")).statusCode(201)

        val id = post(path(request), mapOf("kind" to "COURT_LETTER_COPY", "reference" to REFERENCE))
            .statusCode(201).extract().jsonPath().getString("id")

        val listed = list(request).single()
        // exactly the published fields: a reference or file name added later fails here
        assertThat(listed.keys).containsExactlyInAnyOrder("id", "kind", "suppliedAt", "erasedAt")
        assertThat(listed).containsEntry("id", id).containsEntry("kind", "COURT_LETTER_COPY")
            .containsEntry("erasedAt", null)
        assertThat(listed["suppliedAt"]).isNotNull()

        val erasedAt = post("${path(request)}/$id/erasure", mapOf("reason" to "DATA_SUBJECT_REQUEST"))
            .statusCode(200).extract().jsonPath().getString("erasedAt")

        assertThat(list(request).single()).containsEntry("id", id).containsEntry("erasedAt", erasedAt)
        assertThat(
            db.query(
                "SELECT concat_ws('|', reference, coalesce(file_name, '-'), coalesce(size_bytes::text, '-')) " +
                    "FROM protected_account_client_documents WHERE id = ?",
                UUID.fromString(id),
            ),
        ).isEqualTo("ERASED|-|-")
    }

    @Test
    @TestSecurity(user = "counsel", roles = ["ROLE_LEGAL_COUNSEL"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "counsel"),
            Claim(key = "sub", value = "counsel"),
        ],
    )
    fun `legal counsel lists and an unknown request is 404`() {
        assertThat(list(seedRequest())).isEmpty()
        given().get(path(UUID.randomUUID())).then().statusCode(404)
    }

    @Test
    @TestSecurity(
        user = "other-staff",
        roles = [
            "ROLE_OPERATOR", "ROLE_SUPERVISOR", "ROLE_ADMIN", "ROLE_VIEWER", "ROLE_AUDITOR",
            "ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER",
        ],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "other-staff"),
            Claim(key = "sub", value = "other-staff"),
        ],
    )
    fun `no other staff role may list`() {
        given().get(path(seedRequest())).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_COMPLIANCE", "ROLE_LEGAL_COUNSEL"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "sub", value = "service-account-openbank-services"),
        ],
    )
    fun `a machine holding the granted roles may not list`() {
        given().get(path(seedRequest())).then().statusCode(403)
    }

    private companion object {
        const val UI = "openbank-admin-ui"
        const val REFERENCE = "Jan Dluznik, pobocka 12"
    }
}
