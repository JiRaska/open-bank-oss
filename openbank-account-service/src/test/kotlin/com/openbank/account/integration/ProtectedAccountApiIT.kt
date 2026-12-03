// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Drives the protected-account flow through real HTTP (a reactive Panache repo needs the Vert.x
 * context only a request carries) and asserts the rows and outbox events with plain JDBC — the
 * only way to prove the status change and its events commit together.
 */
@QuarkusTest
@TestProfile(ProtectedAccountApiIT.IsolatedProfile::class)
class ProtectedAccountApiIT {
    class IsolatedProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `held request, court notice, establish, then a second protected account is reported not refused`() {
        val party = UUID.randomUUID()
        val first = seedAccount(party, 1)
        val second = seedAccount(party, 2)

        val id = given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to party, "requestedOn" to today.toString()))
            .post(PATH).then().statusCode(201)
            .extract().jsonPath().also { assertThat(it.getString("status")).isEqualTo("AWAITING_COURT_NOTICE") }
            .getString("id")

        given().contentType(ContentType.JSON).body(mapOf("accountId" to first))
            .post("$PATH/$id/establish").then().statusCode(422)

        given().contentType(ContentType.JSON)
            .body(mapOf("reference" to "12 EXE 1/2026", "receivedOn" to today.toString()))
            .post("$PATH/$id/court-notice").then().statusCode(200)

        given().contentType(ContentType.JSON).body(mapOf("accountId" to first))
            .post("$PATH/$id/establish").then().statusCode(200)
            .extract().jsonPath().also {
                assertThat(it.getString("status")).isEqualTo("ESTABLISHED")
                assertThat(it.getString("duplicateOfAccountId")).isNull()
            }

        val secondId = given().contentType(ContentType.JSON)
            .body(
                mapOf(
                    "partyId" to party,
                    "requestedOn" to today.toString(),
                    "courtNotice" to mapOf("reference" to "34 EXE 2/2026", "receivedOn" to today.toString()),
                ),
            )
            .post(PATH).then().statusCode(201).extract().jsonPath().getString("id")
        val dup = given().contentType(ContentType.JSON).body(mapOf("accountId" to second))
            .post("$PATH/$secondId/establish").then().statusCode(200).extract().jsonPath()
        assertThat(dup.getString("duplicateOfAccountId")).isEqualTo(first.toString())
        assertThat(dup.getString("courtsNotifyBy")).isEqualTo(today.plusDays(7).toString())

        assertThat(outboxTypes(UUID.fromString(id))).containsExactlyInAnyOrder(
            "ProtectedAccountRequested",
            "ProtectedAccountCourtNoticeReceived",
            "ProtectedAccountEstablished",
        )
        assertThat(outboxTypes(UUID.fromString(secondId))).containsExactlyInAnyOrder(
            "ProtectedAccountRequested",
            "ProtectedAccountEstablished",
            "ProtectedAccountDuplicateDetected",
        )
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `another debtor's account answers as not found and nothing is written`() {
        val party = UUID.randomUUID()
        val foreign = seedAccount(UUID.randomUUID(), 3)
        val id = given().contentType(ContentType.JSON)
            .body(
                mapOf(
                    "partyId" to party,
                    "requestedOn" to today.toString(),
                    "courtNotice" to mapOf("reference" to "ref", "receivedOn" to today.toString()),
                ),
            )
            .post(PATH).then().statusCode(201).extract().jsonPath().getString("id")
        given().contentType(ContentType.JSON).body(mapOf("accountId" to foreign))
            .post("$PATH/$id/establish").then().statusCode(404)
        assertThat(outboxTypes(UUID.fromString(id))).containsExactly("ProtectedAccountRequested")
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `missing fields and a future request date are 400`() {
        given().contentType(ContentType.JSON).body(mapOf("requestedOn" to today.toString()))
            .post(PATH).then().statusCode(400)
        given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to UUID.randomUUID(), "requestedOn" to today.plusDays(3).toString()))
            .post(PATH).then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_VIEWER"])
    fun `a viewer cannot record a request`() {
        given().contentType(ContentType.JSON)
            .body(mapOf("partyId" to UUID.randomUUID(), "requestedOn" to today.toString()))
            .post(PATH).then().statusCode(403)
    }

    private fun outboxTypes(aggregate: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT event_type FROM account_outbox WHERE aggregate_id = ?").use { s ->
            s.setObject(1, aggregate)
            s.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    private fun seedAccount(party: UUID, n: Int): UUID {
        val id = UUID.randomUUID()
        val bban = "7777" + (System.nanoTime() % 1_000_000_000_000L).toString().padStart(15, '0') + n
        val checksum = 98 - BigInteger("${bban}123500").mod(BigInteger.valueOf(97)).toInt()
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO accounts (id, account_number, account_type, party_id, product_id, currency_code, status,
                                      opened_at, terms_version)
                VALUES (?, ?, 'CURRENT', ?, ?, 'CZK', 'ACTIVE', now(), 'protected-fixture')
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, id)
                s.setString(2, "CZ${checksum.toString().padStart(2, '0')}${bban.take(20)}")
                s.setObject(3, party)
                s.setObject(4, UUID.randomUUID())
                s.executeUpdate()
            }
        }
        return id
    }

    private companion object {
        const val PATH = "/api/v1/protected-account-requests"
    }
}
