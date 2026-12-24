// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * #20422: a stored value the service cannot read is the server's fault. The list says so with a 500
 * and the log names the payment; it is neither a 400 nor a list that silently lacks the payment.
 */
@QuarkusTest
@QuarkusTestResource(DomesticPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
)
@TestSecurity(user = ACTOR, roles = ["ROLE_PAYMENTS"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = ACTOR),
        Claim(key = "preferred_username", value = ACTOR),
    ],
)
class UnreadableStoredPaymentIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    fun `an unknown stored reject reason is a 500 that names the payment in the log only`() {
        val debtor = UUID.randomUUID()
        val readable = create(debtor)
        val unreadable = create(debtor)
        assertThat(list(debtor).jsonPath().getList<String>("id")).containsExactlyInAnyOrder(readable, unreadable)

        storeRejectReason(unreadable, UNKNOWN_REASON)
        val logged = capturingLog {
            listOf(list(debtor), get(unreadable), get("$unreadable/confirmation")).forEach { response ->
                assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(500)
                assertThat(response.jsonPath().getString("code")).isEqualTo("INTERNAL_ERROR")
                assertThat(response.body.asString()).doesNotContain(UNKNOWN_REASON, unreadable)
            }
        }
        assertThat(logged).filteredOn { it.contains(unreadable) && it.contains(UNKNOWN_REASON) }.hasSize(3)
        assertThat(get(readable).statusCode).isEqualTo(200)

        // A known reason makes the same list readable again: only the stored value was at fault.
        storeRejectReason(unreadable, "TECHNICAL_ERROR")
        assertThat(list(debtor).jsonPath().getList<String>("id")).containsExactlyInAnyOrder(readable, unreadable)
    }

    @Test
    fun `an unknown status in the query stays the caller's mistake`() {
        val response = RestAssured.given().queryParam("status", "NO_SUCH_STATUS").get(PAYMENTS)

        assertThat(response.statusCode).isEqualTo(400)
    }

    private fun list(debtor: UUID): Response =
        RestAssured.given().queryParam("debtorAccountId", debtor.toString()).get(PAYMENTS)

    private fun get(id: String): Response = RestAssured.given().get("$PAYMENTS/$id")

    private fun create(debtor: UUID): String {
        val response = RestAssured.given()
            .contentType("application/json")
            .header("Idempotency-Key", "unreadable-it-${UUID.randomUUID()}")
            .body(
                """{"debtorAccountId":"$debtor","debtorAccountNumber":"1234567899",
                "debtorBankCode":"0800","debtorName":"Synthetic payer","creditorAccountNumber":"9876543211",
                "creditorBankCode":"0100","creditorName":"Synthetic payee","amount":10.00,"currency":"CZK",
                "priority":"STANDARD"}""",
            ).post(PAYMENTS)
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(201)
        return response.jsonPath().getString("id")
    }

    private fun storeRejectReason(id: String, reason: String) = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "UPDATE domestic_payments SET status = 'REJECTED', reject_reason = ? WHERE payment_id = ?",
        ).use { statement ->
            statement.setString(1, reason)
            statement.setObject(2, UUID.fromString(id))
            assertThat(statement.executeUpdate()).isEqualTo(1)
        }
    }

    private fun capturingLog(block: () -> Unit): List<String> {
        val messages = CopyOnWriteArrayList<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                messages += record.message.format(*record.parameters.orEmpty())
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(MAPPER_LOGGER)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return messages
    }

    private companion object {
        const val PAYMENTS = "/api/v1/domestic-payments"
        const val UNKNOWN_REASON = "WRITTEN_BY_HAND"
        const val MAPPER_LOGGER = "com.openbank.domestic.infrastructure.rest.UnreadableDomesticPaymentMapper"
    }
}

private const val ACTOR = "00000000-0000-0000-0000-000000000422"
