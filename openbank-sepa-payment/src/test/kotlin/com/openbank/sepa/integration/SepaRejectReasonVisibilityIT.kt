// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.openbank.libs.domain.money.Money
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.it.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * The customer edge reads a rejection that is withheld as DECLINED, and never a detail; staff read the
 * recorded reason. Over real HTTP, on both reads of the resource.
 */
@QuarkusTest
@QuarkusTestResource(SepaPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class SepaRejectReasonVisibilityIT {

    @Inject
    lateinit var payments: SepaPaymentRepository

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the customer edge reads a withheld reason as declined and never a detail`() {
        val withheld = SepaRejectReason.entries.filter { it.withheldFromCustomer && it != SepaRejectReason.DECLINED }
        assertThat(withheld).contains(
            SepaRejectReason.DEBTOR_ACCOUNT_BLOCKED,
            SepaRejectReason.ACCOUNT_FROZEN,
            SepaRejectReason.ACCOUNT_CLOSED,
        )
        for (reason in withheld) {
            for (shown in reads(rejected(reason))) {
                assertThat(shown.getString("status")).isEqualTo("REJECTED")
                assertThat(shown.getString("rejectReason")).describedAs("$reason").isEqualTo("DECLINED")
                assertThat(shown.getString("rejectDetail")).isNull()
            }
        }
        for (reason in SepaRejectReason.entries.filterNot { it.withheldFromCustomer }) {
            for (shown in reads(rejected(reason))) {
                assertThat(shown.getString("rejectReason")).isEqualTo(reason.name)
                assertThat(shown.getString("rejectDetail")).isNull()
            }
        }
        for (shown in reads(held())) assertThat(shown.getString("status")).isEqualTo("RECEIVED")
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `staff read the recorded reason and detail`() {
        for (reason in SepaRejectReason.entries - SepaRejectReason.DECLINED) {
            for (shown in reads(rejected(reason))) {
                assertThat(shown.getString("rejectReason")).isEqualTo(reason.name)
                assertThat(shown.getString("rejectDetail")).isEqualTo(DETAIL)
            }
        }
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `staff read that a payment is held and cannot change its status`() {
        val payment = held()
        for (shown in reads(payment)) assertThat(shown.getString("status")).isEqualTo("HELD")
        for (target in listOf("VALIDATED", "REJECTED", "CANCELLED")) {
            given().contentType("application/json")
                .body("""{"targetStatus":"$target","rejectReason":"TECHNICAL_ERROR"}""")
                .patch("/api/v1/sepa-payments/${payment.id}/status").then().statusCode(409)
        }
        for (shown in reads(payment)) assertThat(shown.getString("status")).isEqualTo("HELD")
    }

    @Test
    fun `the published contract lists every reject reason`() {
        val spec = Yaml().load<Map<String, Any?>>(File("src/main/resources/openapi.yaml").readText())
        val reason = listOf("components", "schemas", "SepaPaymentResponse", "properties", "rejectReason")
            .fold(spec) { node, key -> node.at(key) }
        assertThat((reason["enum"] as List<*>).filterNotNull())
            .containsExactlyInAnyOrderElementsOf(SepaRejectReason.entries.map { it.name })
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.at(key: String) = checkNotNull(this[key]) { "missing $key" } as Map<String, Any?>

    private fun reads(payment: SepaPayment): List<JsonPath> {
        val byId = given().get("/api/v1/sepa-payments/${payment.id}").then().statusCode(200).extract().jsonPath()
        val listed = given().queryParam("debtorAccountId", payment.debtorAccountId).get("/api/v1/sepa-payments")
            .then().statusCode(200).extract().jsonPath().apply { setRootPath("[0]") }
        assertThat(listed.getString("id")).isEqualTo(payment.id.toString())
        return listOf(byId, listed)
    }

    private fun held() = seeded(SepaPaymentStatus.HELD, reason = null)

    private fun rejected(reason: SepaRejectReason) = seeded(SepaPaymentStatus.REJECTED, reason)

    private fun seeded(status: SepaPaymentStatus, reason: SepaRejectReason?): SepaPayment {
        val id = UUID.randomUUID()
        val now = Instant.now()
        val payment = SepaPayment(
            id = id, idempotencyKey = "visibility-$id", type = SepaPaymentType.SCT,
            status = status, debtorAccountId = UUID.randomUUID(),
            debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
            creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
            creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
            remittanceInfo = null, endToEndId = "visibility", rejectReason = reason,
            rejectDetail = reason?.let { DETAIL },
            submittedAt = now, completedAt = null, createdAt = now, updatedAt = now,
            heldAt = now.takeIf { status == SepaPaymentStatus.HELD },
        )
        return runOnSafeVertxContext {
            payments.save(
                payment,
                SepaPaymentOutboxMessage(aggregateId = id, eventType = "test.seeded", payload = "{}", createdAt = now),
            )
        }
    }

    private companion object {
        const val EDGE = "service-account-openbank-edge"
        const val DETAIL = "synthetic detail"
    }
}
