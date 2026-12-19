// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

class SyntheticTransferRelayConfig : QuarkusTestResourceLifecycleManager {
    override fun start(): Map<String, String> = mapOf(
        "openbank.synthetic.trusted-principals" to "",
        "openbank.synthetic-transfer.relay-enabled" to "true",
        "openbank.outbox.dispatch-enabled" to "false",
    )

    override fun stop() = Unit
}

/**
 * HTTP boundary tests for the method-scoped, default-off Customer Edge synthetic taint relay.
 * The service-wide trusted-principal list is deliberately empty in this profile.
 */
@QuarkusTest
@QuarkusTestResource(SyntheticTransferRelayConfig::class)
@QuarkusTestResource(PostgresRedpandaTestResource::class)
class SyntheticTransferRelayIT {

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
            Claim(key = "sub", value = "synthetic-transfer-relay-edge"),
        ],
    )
    fun `exact Edge client with marker is accepted on the opted-in route`() {
        val transfer = submitSyntheticTransfer(tainted = true)
        assertThat(transfer.statusCode).isEqualTo(201)
        assertThat(transactionSynthetic(UUID.fromString(transfer.jsonPath().getString("id")))).isTrue()
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
            Claim(key = "sub", value = "synthetic-transfer-relay-edge"),
        ],
    )
    fun `exact Edge client without the marker cannot use the synthetic route`() {
        assertThat(submitSyntheticTransfer(tainted = false).statusCode).isEqualTo(403)
    }

    @Test
    @TestSecurity(user = FOREIGN_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "preferred_username", value = FOREIGN_PRINCIPAL),
            Claim(key = "sub", value = "synthetic-transfer-relay-foreign"),
        ],
    )
    fun `foreign authenticated client with marker cannot use the synthetic route`() {
        assertThat(submitSyntheticTransfer(tainted = true).statusCode).isEqualTo(403)
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-unverified"),
            Claim(key = "sub", value = "synthetic-transfer-relay-forged"),
        ],
    )
    fun `unverified service account claims with marker cannot use the synthetic route`() {
        assertThat(submitSyntheticTransfer(tainted = true).statusCode).isEqualTo(403)
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
            Claim(key = "sub", value = "synthetic-transfer-relay-edge"),
        ],
    )
    fun `ordinary transaction endpoint does not inherit the route relay`() {
        val source = UUID.randomUUID()
        val target = UUID.randomUUID()
        val request = """
            {
              "idempotencyKey": "${UUID.randomUUID()}",
              "type": "TRANSFER",
              "sourceAccountId": "$source",
              "targetAccountId": "$target",
              "amount": "0.01",
              "currencyCode": "CZK",
              "baseAmount": "0.01",
              "baseCurrencyCode": "CZK",
              "initiatedByPartyId": "${UUID.randomUUID()}",
              "scaExemption": "PSD2_RTS_ART15_OWN_ACCOUNT",
              "description": "ordinary route relay boundary IT",
              "valueDate": "${LocalDate.now()}",
              "bookingDate": "${LocalDate.now()}"
            }
        """.trimIndent()

        val response = RestAssured.given()
            .contentType("application/json")
            .header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE)
            .body(request)
            .post("/api/v1/transactions")

        assertThat(response.statusCode).isEqualTo(201)
        assertThat(transactionSynthetic(UUID.fromString(response.jsonPath().getString("id")))).isFalse()
    }

    private fun submitSyntheticTransfer(tainted: Boolean) = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", "synthetic-transfer:$PARTY_ID:$BANK_DATE:OUTBOUND")
        .apply { if (tainted) header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.TRUE_VALUE) }
        .body(
            """
                {
                  "partyId": "$PARTY_ID",
                  "sourceAccountId": "$SOURCE_ID",
                  "targetAccountId": "$TARGET_ID",
                  "runDate": "$BANK_DATE",
                  "direction": "OUTBOUND"
                }
            """.trimIndent(),
        )
        .post("/api/v1/transactions/synthetic-transfer")

    private fun transactionSynthetic(id: UUID): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT synthetic FROM transactions WHERE id = ?").use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { result ->
                check(result.next()) { "expected transaction row $id" }
                result.getBoolean("synthetic")
            }
        }
    }

    companion object {
        private const val EDGE_PRINCIPAL = "service-account-openbank-edge"
        private const val FOREIGN_PRINCIPAL = "service-account-openbank-interest"
        private val PARTY_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000021")
        private val SOURCE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000022")
        private val TARGET_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000023")
        private val BANK_DATE: LocalDate = LocalDate.now(AccountingClock.BANK_ZONE)
    }
}
