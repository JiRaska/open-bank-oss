// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@TestProfile(BillingFeePostingIT.Profile::class)
class BillingFeePostingIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresTestResource::class.java,
                mapOf("db" to "ledger_billing_fee_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(SyntheticTransferEvidenceIT.NoBrokerResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.ledger.billing-fee-endpoint.enabled" to "true",
            "authz.enforce" to "false",
            "quarkus.otel.sdk.disabled" to "true",
        )
    }

    @Inject
    lateinit var db: DataSource

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `posts exactly one charge and reversal across exact and conflicting replays`() {
        val pocket = UUID.randomUUID()
        val key = "fee-it-${UUID.randomUUID()}"
        val charge = charge(key, pocket).then().statusCode(201).extract().jsonPath()
        val journal = charge.getString("id")
        val chargeTxId = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        assertThat(charge.getString("transactionId")).isEqualTo(chargeTxId.toString())
        assertThat(charge.getString("origin.kind")).isEqualTo("BILLING_FEE")
        assertThat(charge.getString("origin.submitter")).isEqualTo(BILLING)
        assertThat(charge.getList<String>("lines.side")).containsExactly("DEBIT", "CREDIT")
        assertThat(charge.getString("lines[0].subAccountId")).isEqualTo(pocket.toString())
        assertThat(charge.getString("lines[1].subAccountId")).isNull()
        assertThat(charge(key, pocket, amount = "4.5").then().statusCode(201).extract().path<String>("id"))
            .isEqualTo(journal)
        charge(key, pocket, amount = "4.51").then().statusCode(409)
        charge(key, pocket, accountingClass = "CUSTOMER_DEPOSIT_TERM").then().statusCode(409)
        charge("fee-it-${UUID.randomUUID()}", pocket, accountingClass = "FX_SPOT_POSITION").then().statusCode(422)

        val keys = List(2) { "fee-reversal-it-${UUID.randomUUID()}" }
        val gate = CyclicBarrier(keys.size)
        val workers = Executors.newFixedThreadPool(keys.size)
        val responses = try {
            keys.map { candidate ->
                workers.submit<Response> {
                    gate.await(30, TimeUnit.SECONDS)
                    reverse(candidate, journal)
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        assertThat(responses.map { it.statusCode }).containsExactlyInAnyOrder(201, 409)
        val winner = responses.indexOfFirst { it.statusCode == 201 }
        val reverseKey = keys[winner]
        val reversal = responses[winner].jsonPath()
        val reversalTxId = UUID.nameUUIDFromBytes(reverseKey.toByteArray(Charsets.UTF_8))
        assertThat(reversal.getString("transactionId")).isEqualTo(reversalTxId.toString())
        assertThat(reversal.getList<String>("lines.side")).containsExactly("CREDIT", "DEBIT")
        assertThat(reversal.getString("lines[0].subAccountId")).isEqualTo(pocket.toString())
        assertThat(reverse(reverseKey, journal).then().statusCode(201).extract().path<String>("id"))
            .isEqualTo(reversal.getString("id"))
        reverse("fee-reversal-it-${UUID.randomUUID()}", journal).then().statusCode(409)
        reverse("fee-reversal-it-${UUID.randomUUID()}", reversal.getString("id")).then().statusCode(409)

        assertThat(journalCount(chargeTxId)).isEqualTo(1)
        assertThat(journalCount(reversalTxId)).isEqualTo(1)
        val reversalOf = db.connection.use { connection ->
            connection.prepareStatement("SELECT origin_reversal_of_transaction_id FROM journal_entries WHERE id = ?")
                .use { query ->
                    query.setObject(1, UUID.fromString(reversal.getString("id")))
                    query.executeQuery().use { rows ->
                        check(rows.next())
                        rows.getObject(1, UUID::class.java)
                    }
                }
        }
        assertThat(reversalOf).isEqualTo(chargeTxId)
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "billing-posting-test"),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `verified billing cannot call the generic journal post even in advisory mode`() {
        val transactionId = UUID.randomUUID()
        val body = """
            {
              "idempotencyKey":"generic-it-$transactionId",
              "transactionId":"$transactionId",
              "entryDate":"2026-01-20",
              "valueDate":"2026-01-20",
              "createdBy":"$transactionId",
              "lines":[]
            }
        """.trimIndent()
        given().contentType("application/json").body(body)
            .post("/api/v1/journals").then().statusCode(403)
        assertThat(journalCount(transactionId)).isZero()
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "foreign-client-test"),
            Claim(key = "azp", value = "openbank-other"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `matching username from another client cannot post a billing fee`() {
        charge("fee-it-${UUID.randomUUID()}", UUID.randomUUID()).then().statusCode(403)
    }

    private fun charge(
        key: String,
        pocket: UUID,
        amount: String = "4.50",
        accountingClass: String = "CUSTOMER_DEPOSIT_DEMAND",
    ) = given().contentType("application/json").header("Idempotency-Key", key)
        .body(
            """{"pocketId":"$pocket","amount":$amount,"currency":"CZK","accountingClass":"$accountingClass"}""",
        ).post(PATH)

    private fun reverse(key: String, journal: String) = given().header("Idempotency-Key", key)
        .post("$PATH/$journal/reversal")

    private fun journalCount(txId: UUID): Int = db.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM journal_entries WHERE transaction_id = ?").use { query ->
            query.setObject(1, txId)
            query.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    companion object {
        const val BILLING = "service-account-openbank-billing"
        private const val PATH = "/api/v1/journals/billing-fees"
    }
}
