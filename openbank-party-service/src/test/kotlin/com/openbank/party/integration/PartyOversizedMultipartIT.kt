// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.sql.DataSource

/** Exercises both transport framing and decoded-file size limits. */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_oversized_multipart_it")],
)
class PartyOversizedMultipartIT {
    @TestHTTPResource
    lateinit var baseUri: URI

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(
        user = "test-sub",
        roles = ["ROLE_CUSTOMER", "ROLE_VIEWER", "ROLE_OPERATOR"],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "test-sub"),
            Claim(key = "preferred_username", value = "00000000-0000-0000-0000-000000000099"),
        ],
    )
    fun `oversized multipart is rejected by both transport and decoded file limits`() {
        val headers = (
            "--oversized\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"oversize.pdf\"\r\n" +
                "Content-Type: application/pdf\r\n\r\n"
            ).toByteArray()
        val body = headers + ByteArray(11 * 1024 * 1024) + "\r\n--oversized--\r\n".toByteArray()
        val partyId = createPartyOwnedBy("test-sub")
        oversizedRequest(partyId, "content-length", HttpRequest.BodyPublishers.ofByteArray(body))
        oversizedRequest(partyId, "chunked", HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body) })
        assertThat(documentCount(partyId)).isZero()

        val response = given()
            .multiPart("type", "PASSPORT")
            .multiPart("file", "oversize.pdf", ByteArray(MAX_FILE_BYTES + 1), "application/pdf")
            .`when`().post("/api/v1/parties/$partyId/documents/upload")
            .then().statusCode(HTTP_REQUEST_ENTITY_TOO_LARGE)
            .contentType("application/json")
            .extract().jsonPath()

        assertThat(response.getString("code")).isEqualTo("FILE_TOO_LARGE")
        assertThat(response.getInt("maxBytes")).isEqualTo(MAX_FILE_BYTES)
        assertThat(documentCount(partyId)).isZero()
    }

    private fun oversizedRequest(partyId: UUID, framing: String, body: HttpRequest.BodyPublisher) {
        val request = HttpRequest.newBuilder(baseUri.resolve("/api/v1/parties/$partyId/documents/upload"))
            .header("Content-Type", "multipart/form-data; boundary=oversized")
            .POST(body)
            .build()
        val response = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build()
            .send(request, HttpResponse.BodyHandlers.ofString())

        assertThat(response.statusCode()).describedAs(framing).isEqualTo(HTTP_REQUEST_ENTITY_TOO_LARGE)
        assertThat(response.body()).describedAs(framing).doesNotContain("FILE_TOO_LARGE")
    }

    private fun createPartyOwnedBy(ownerSub: String): UUID {
        val partyId = UUID.randomUUID()
        given().contentType("application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(
                """{"id":"$partyId","partyType":"INDIVIDUAL","legalName":"Oversized upload",""" +
                    """"email":"oversized-$partyId@openbank.test"}""",
            )
            .`when`().post("/api/v1/parties")
            .then().statusCode(HTTP_CREATED)

        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE parties SET keycloak_sub = ? WHERE party_id = ?").use { update ->
                update.setString(1, ownerSub)
                update.setObject(2, partyId)
                assertThat(update.executeUpdate()).isEqualTo(1)
            }
        }
        return partyId
    }

    private fun documentCount(partyId: UUID): Int = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM party_document_files WHERE party_id = ?").use { query ->
            query.setObject(1, partyId)
            query.executeQuery().use { row ->
                row.next()
                row.getInt(1)
            }
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 10 * 1024 * 1024
        const val HTTP_CREATED = 201
        const val HTTP_REQUEST_ENTITY_TOO_LARGE = 413
    }
}
