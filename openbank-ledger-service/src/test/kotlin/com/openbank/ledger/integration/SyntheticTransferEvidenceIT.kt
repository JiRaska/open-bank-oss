// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(SyntheticTransferEvidenceIT.FixtureProfile::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SyntheticTransferEvidenceIT {

    class NoBrokerResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("ledger-events-out")

        override fun stop() = InMemoryConnector.clear()
    }

    class FixtureProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresTestResource::class.java,
                mapOf("db" to "openbank_ledger_canary_proof_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(NoBrokerResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            // Prove the method-scoped relay works without a service-wide Transaction grant.
            "openbank.synthetic.trusted-principals" to "",
            "openbank.synthetic-transfer.relay-enabled" to "true",
            "openbank.synthetic-transfer.source-account-id" to SOURCE_ID,
            "openbank.synthetic-transfer.target-account-id" to TARGET_ID,
            "quarkus.devservices.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.otel.sdk.disabled" to "true",
            "quarkus.scheduler.enabled" to "false",
        )
    }

    private val syntheticId = UUID.randomUUID()
    private val ordinaryId = UUID.randomUUID()
    private val ambiguousId = UUID.randomUUID()
    private val bookedId = UUID.randomUUID()
    private lateinit var journalId: UUID

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @Order(1)
    @TestSecurity(user = WRITER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-transaction"),
            Claim(key = "preferred_username", value = WRITER),
            Claim(key = "sub", value = "synthetic-transfer-it-writer"),
        ],
    )
    fun `book the synthetic and ordinary control journals`() {
        journalId = book(syntheticId, synthetic = true)
        // A Transaction token cannot set the bit on the ordinary journal route: the relay is
        // attached only to the two synthetic posting methods.
        book(ordinaryId, synthetic = false, claimedSynthetic = true)
        assertSyntheticStored(syntheticId, expected = true)
        assertSyntheticStored(ordinaryId, expected = false)
        assertThat(book(ambiguousId, synthetic = true)).isNotEqualTo(book(ambiguousId, synthetic = true))
        bookAttributedSynthetic()
        assertSyntheticStored(bookedId, expected = true)
    }

    @Test
    @Order(2)
    @TestSecurity(user = WRITER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-transaction"),
            Claim(key = "preferred_username", value = WRITER),
            Claim(key = "sub", value = "synthetic-transfer-it-writer-no-claim"),
        ],
    )
    fun `booked route refuses a synthetic flag without the relay claim`() {
        val transactionId = UUID.randomUUID()
        val response = postBooked(transactionId = transactionId, syntheticClaim = false, suppliedSynthetic = true)
        assertThat(response.statusCode).isEqualTo(403)
        assertJournalAbsent(transactionId)
    }

    @Test
    @Order(3)
    @TestSecurity(user = OTHER_API_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = OTHER_API_CLIENT),
            Claim(key = "preferred_username", value = OTHER_API_PRINCIPAL),
            Claim(key = "sub", value = "synthetic-transfer-it-unrelated"),
        ],
    )
    fun `another API identity cannot relay synthetic taint`() {
        val transactionId = UUID.randomUUID()
        val response = given().contentType("application/json")
            .header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE)
            .body(postJournalPayload(transactionId))
            .post("/api/v1/journals/synthetic")
        assertThat(response.statusCode).isEqualTo(403)
        assertJournalAbsent(transactionId)
    }

    @Test
    @Order(4)
    @TestSecurity(user = READER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-synthetic-transfer-verifier"),
            Claim(key = "preferred_username", value = READER),
            Claim(key = "sub", value = "synthetic-transfer-it-verifier"),
        ],
    )
    fun `the verifier receives only one scoped synthetic posting`() {
        val proof = given().get("$PROOF_PATH/$syntheticId")
        assertThat(proof.statusCode).isEqualTo(200)
        assertThat(proof.getHeader("Cache-Control")).isEqualTo("no-store")
        val body = proof.jsonPath()
        assertThat(body.getUUID("journalId")).isEqualTo(journalId)
        assertThat(body.getUUID("transactionId")).isEqualTo(syntheticId)
        assertThat(body.getString("debitAccountId")).isEqualTo(SOURCE_ID)
        assertThat(body.getString("creditAccountId")).isEqualTo(TARGET_ID)
        assertThat(body.getInt("postingCount")).isEqualTo(1)
        assertThat(body.getInt("amountMinor")).isEqualTo(1)
        assertThat(body.getBoolean("synthetic")).isTrue()
        assertThat(given().get("$PROOF_PATH/$ordinaryId").statusCode).isEqualTo(404)
        assertThat(given().get("$PROOF_PATH/$ambiguousId").statusCode).isEqualTo(404)
        assertThat(given().get("$PROOF_PATH/${UUID.randomUUID()}").statusCode).isEqualTo(404)
    }

    @Test
    @Order(5)
    @TestSecurity(user = "ordinary-api-client", roles = ["ROLE_API"])
    fun `a generic API caller cannot receive proof`() {
        assertThat(given().get("$PROOF_PATH/$syntheticId").statusCode).isEqualTo(403)
    }

    @Test
    @Order(6)
    @TestSecurity(user = WRITER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-transaction"),
            Claim(key = "preferred_username", value = WRITER),
            Claim(key = "sub", value = "synthetic-transfer-it-outside-fixture"),
        ],
    )
    fun `the transaction relay cannot taint a different account pair`() {
        val transactionId = UUID.randomUUID()
        val payload = postJournalPayload(
            transactionId,
            source = SOURCE_ID,
            target = UUID.randomUUID().toString(),
        )
        val response = given().contentType("application/json")
            .header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE)
            .body(payload)
            .post("/api/v1/journals/synthetic")
        assertThat(response.statusCode).isEqualTo(403)
        assertJournalAbsent(transactionId)
    }

    @Test
    @Order(7)
    @TestSecurity(user = WRITER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-transaction"),
            Claim(key = "preferred_username", value = WRITER),
            Claim(key = "sub", value = "synthetic-transfer-it-ordinary-booking"),
        ],
    )
    fun `a normal Transaction booked journal remains real`() {
        val transactionId = UUID.randomUUID()
        val response = postBooked(transactionId, syntheticClaim = false, suppliedSynthetic = false)
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(201)
        assertThat(response.jsonPath().getBoolean("synthetic")).isFalse()
        assertSyntheticStored(transactionId, expected = false)
    }

    @Test
    @Order(8)
    @TestSecurity(user = WRITER, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-transaction"),
            Claim(key = "preferred_username", value = WRITER),
            Claim(key = "sub", value = "synthetic-transfer-it-booked-outside-fixture"),
        ],
    )
    fun `the booked Transaction relay cannot taint an unconfigured account pair`() {
        val transactionId = UUID.randomUUID()
        val response = postBooked(
            transactionId,
            syntheticClaim = true,
            source = SOURCE_ID,
            target = UUID.randomUUID().toString(),
        )
        assertThat(response.statusCode).isEqualTo(403)
        assertJournalAbsent(transactionId)
    }

    private fun book(transactionId: UUID, synthetic: Boolean, claimedSynthetic: Boolean = synthetic): UUID {
        val response = given().contentType("application/json")
            .apply { if (claimedSynthetic) header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE) }
            .body(postJournalPayload(transactionId))
            .post(if (synthetic) "/api/v1/journals/synthetic" else "/api/v1/journals")
        assertThat(response.statusCode).isEqualTo(201)
        assertThat(response.jsonPath().getBoolean("synthetic")).isEqualTo(synthetic)
        return response.jsonPath().getUUID("id")
    }

    private fun postJournalPayload(
        transactionId: UUID,
        source: String = SOURCE_ID,
        target: String = TARGET_ID,
        amount: String = "0.01",
        currency: String = "CZK",
        baseAmount: String = amount,
    ): String {
        val date = LocalDate.now(ZoneOffset.UTC)
        return """
            {
              "idempotencyKey": "${UUID.randomUUID()}",
              "transactionId": "$transactionId",
              "entryDate": "$date",
              "valueDate": "$date",
              "createdBy": "$source",
              "lines": [
                {"glAccountId":"$DEPOSIT_CONTROL","subAccountId":"$source","side":"DEBIT",
                 "amount":"$amount","currencyCode":"$currency","baseAmount":"$baseAmount","baseCurrencyCode":"$currency"},
                {"glAccountId":"$DEPOSIT_CONTROL","subAccountId":"$target","side":"CREDIT",
                 "amount":"$amount","currencyCode":"$currency","baseAmount":"$baseAmount","baseCurrencyCode":"$currency"}
              ]
            }
        """.trimIndent()
    }

    private fun bookAttributedSynthetic() {
        val response = postBooked(bookedId, syntheticClaim = true)
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(201)
        assertThat(response.jsonPath().getBoolean("synthetic")).isTrue()
    }

    private fun postBooked(
        transactionId: UUID,
        syntheticClaim: Boolean,
        suppliedSynthetic: Boolean = syntheticClaim,
        source: String = SOURCE_ID,
        target: String = TARGET_ID,
        amount: String = "0.01",
        currency: String = "CZK",
        baseAmount: String = amount,
    ) = given()
        .contentType("application/json")
        .header("Idempotency-Key", "synthetic-transfer:$transactionId")
        .apply { if (syntheticClaim) header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE) }
        .body(
            """
            {
              "journal": {
                "idempotencyKey":"synthetic-transfer:$transactionId",
                "transactionId":"$transactionId",
                "entryDate":"${LocalDate.now(ZoneOffset.UTC)}",
                "valueDate":"${LocalDate.now(ZoneOffset.UTC)}",
                "createdBy":"$source",
                "lines":[
                  {"glAccountId":"$DEPOSIT_CONTROL","subAccountId":"$source","side":"DEBIT",
                   "amount":"$amount","currencyCode":"$currency","baseAmount":"$baseAmount","baseCurrencyCode":"$currency"},
                  {"glAccountId":"$DEPOSIT_CONTROL","subAccountId":"$target","side":"CREDIT",
                   "amount":"$amount","currencyCode":"$currency","baseAmount":"$baseAmount","baseCurrencyCode":"$currency"}
                ]
              },
              "booking":{"contextVersionId":"$BOOKING_CONTEXT_ID","legalEntityId":"$LEGAL_ENTITY_ID",
                         "operatingMode":"DOMESTIC"},
              "synthetic":$suppliedSynthetic
            }
            """.trimIndent(),
        ).post("/api/v1/journals/booked")

    private fun assertSyntheticStored(transactionId: UUID, expected: Boolean) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT synthetic FROM journal_entries WHERE transaction_id = ?",
            ).use { statement ->
                statement.setObject(1, transactionId)
                statement.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getBoolean("synthetic")).isEqualTo(expected)
                    assertThat(rows.next()).isFalse()
                }
            }
        }
    }

    private fun assertJournalAbsent(transactionId: UUID) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM journal_entries WHERE transaction_id = ?",
            ).use { statement ->
                statement.setObject(1, transactionId)
                statement.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
            }
        }
    }

    private companion object {
        const val SOURCE_ID = "00000000-0000-4000-8000-000000000012"
        const val TARGET_ID = "00000000-0000-4000-8000-000000000013"
        const val DEPOSIT_CONTROL = "a0000000-0000-0000-0000-000000000002"
        const val BOOKING_CONTEXT_ID = "00000000-0000-4000-8000-000000000022"
        const val LEGAL_ENTITY_ID = "00000000-0000-4000-8000-000000000023"
        const val WRITER = "service-account-openbank-transaction"
        const val OTHER_API_CLIENT = "openbank-other"
        const val OTHER_API_PRINCIPAL = "service-account-openbank-other"
        const val READER = "service-account-openbank-synthetic-transfer-verifier"
        const val PROOF_PATH = "/api/v1/journals/synthetic/transactions"
    }
}
