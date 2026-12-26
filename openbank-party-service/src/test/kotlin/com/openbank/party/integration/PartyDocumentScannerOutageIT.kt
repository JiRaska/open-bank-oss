// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Real HTTP fail-closed behavior when no scanner accepts a connection. */
@QuarkusTest
@TestProfile(PartyDocumentScannerOutageIT.OutageProfile::class)
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_scanner_outage_it")],
)
class PartyDocumentScannerOutageIT {
    class OutageProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.malware-scanner.host" to "127.0.0.1",
            "openbank.malware-scanner.port" to "1",
            "openbank.malware-scanner.connect-timeout" to "100ms",
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(
        user = "00000000-0000-0000-0000-000000000099",
        roles = ["ROLE_CUSTOMER", "ROLE_VIEWER", "ROLE_OPERATOR"],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "test-sub"),
            Claim(key = "preferred_username", value = "00000000-0000-0000-0000-000000000099"),
        ],
    )
    fun `scanner outage returns 503 and persists no document`() {
        val partyId = createOwnedParty()

        val unsupported = given()
            .multiPart("type", "PASSPORT")
            .multiPart("file", "not-a-document.txt", "ordinary text".toByteArray(), "text/plain")
            .multiPart("filename", "not-a-document.txt")
            .multiPart("mimeType", "text/plain")
            .`when`().post("/api/v1/parties/$partyId/documents/upload")
            .then().statusCode(415).contentType("application/json").extract().body().jsonPath()
        assertThat(unsupported.getString("code")).isEqualTo("UNSUPPORTED_DOCUMENT_CONTENT")
        assertThat(unsupported.getInt("status")).isEqualTo(415)
        assertThat(unsupported.getString("message")).isEqualTo("Only PDF, JPEG and PNG document content is supported")
        assertThat(UUID.fromString(unsupported.getString("traceId"))).isNotNull()

        val response = given()
            .multiPart("type", "PASSPORT")
            .multiPart("file", "clean.pdf", "%PDF-1.4\nordinary document".toByteArray(), "application/pdf")
            .multiPart("filename", "clean.pdf")
            .multiPart("mimeType", "application/pdf")
            .`when`().post("/api/v1/parties/$partyId/documents/upload")
            .then().statusCode(503).contentType("application/json").extract().body().jsonPath()
        assertThat(response.getString("code")).isEqualTo("MALWARE_SCAN_UNAVAILABLE")
        assertThat(response.getInt("status")).isEqualTo(503)
        assertThat(response.getString("message")).isEqualTo("Document malware scanning is temporarily unavailable")
        assertThat(response.get<Any>("traceId")).isInstanceOf(String::class.java)
        assertThat(Instant.parse(response.getString("timestamp"))).isNotNull()

        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT count(*) FROM party_document_files WHERE party_id = ?").use {
                it.setObject(1, partyId)
                it.executeQuery().use { row ->
                    row.next()
                    assertThat(row.getInt(1)).isZero()
                }
            }
        }
    }

    /** The insert names the columns that a release from before V31 knows. */
    @Test
    @TestSecurity(
        user = "00000000-0000-0000-0000-000000000099",
        roles = ["ROLE_CUSTOMER", "ROLE_VIEWER", "ROLE_OPERATOR"],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "test-sub"),
            Claim(key = "preferred_username", value = "00000000-0000-0000-0000-000000000099"),
        ],
    )
    fun `a file stored without a scan status is PENDING and is not served unscanned`() {
        val partyId = createOwnedParty()
        val fileId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO party_document_files " +
                    "(id, party_id, document_type, file_name, mime_type, content, uploaded_at) " +
                    "VALUES (?, ?, 'PASSPORT', 'clean.pdf', 'application/pdf', ?, now())",
            ).use {
                it.setObject(1, fileId)
                it.setObject(2, partyId)
                it.setBytes(3, "%PDF-1.4\nordinary document".toByteArray())
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
        assertThat(scanStatus(fileId)).isEqualTo("PENDING")

        val refusal = given().`when`().get("/api/v1/parties/$partyId/documents/$fileId/content")
            .then().statusCode(503).contentType("application/json").extract().body().jsonPath()

        assertThat(refusal.getString("code")).isEqualTo("MALWARE_SCAN_UNAVAILABLE")
        assertThat(scanStatus(fileId)).isEqualTo("PENDING")
    }

    private fun scanStatus(fileId: UUID): String = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT scan_status FROM party_document_files WHERE id = ?").use {
            it.setObject(1, fileId)
            it.executeQuery().use { row ->
                assertThat(row.next()).isTrue()
                row.getString(1)
            }
        }
    }

    private fun createOwnedParty(): UUID {
        val partyId = UUID.randomUUID()
        given().contentType("application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(
                """{"id":"$partyId","partyType":"INDIVIDUAL","legalName":"Scanner outage",""" +
                    """"email":"outage-$partyId@openbank.test"}""",
            )
            .`when`().post("/api/v1/parties").then().statusCode(201)
        dataSource.connection.use { connection ->
            // keycloak_sub is unique, and every test signs in as the same subject.
            connection.createStatement().use {
                it.executeUpdate("UPDATE parties SET keycloak_sub = NULL WHERE keycloak_sub = 'test-sub'")
            }
            connection.prepareStatement("UPDATE parties SET keycloak_sub = 'test-sub' WHERE party_id = ?").use {
                it.setObject(1, partyId)
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
        return partyId
    }
}
