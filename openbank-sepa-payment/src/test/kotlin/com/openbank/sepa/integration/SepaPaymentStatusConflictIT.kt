// SPDX-License-Identifier: Apache-2.0

package com.openbank.sepa.integration

import com.openbank.libs.domain.money.Money
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.it.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * The published 409 of `PATCH /api/v1/sepa-payments/{paymentId}/status` (#19423): a payment that may have
 * been sent to the scheme is neither cancelled nor rejected, and the answer has the declared shape.
 */
@QuarkusTest
@QuarkusTestResource(SepaPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class SepaPaymentStatusConflictIT {

    @Inject
    lateinit var payments: SepaPaymentRepository

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `a payment that may have been sent answers the declared 409 and keeps its status`() {
        val refused = listOf(
            Triple("VALIDATED", "scheme_dispatched_at = now()", "CANCELLED"),
            Triple("VALIDATED", "scheme_dispatched_at = now()", "REJECTED"),
            Triple("VALIDATED", "scheme_dispatch_tracked = NULL", "CANCELLED"),
            Triple("PROCESSING", "scheme_dispatched_at = now()", "REJECTED"),
            Triple("PROCESSING", "scheme_dispatch_tracked = NULL", "REJECTED"),
        )
        for ((status, marker, target) in refused) {
            val id = payment("status = '$status', $marker")

            val body = patch(id, target).then().statusCode(409).extract().jsonPath()

            assertThat(body.getString("code")).describedAs("$status $marker $target").isEqualTo("CONFLICT")
            assertThat(body.getInt("status")).isEqualTo(409)
            assertThat(status(id)).isEqualTo(status)
        }
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `a payment that was never sent can still be cancelled and rejected`() {
        for (target in listOf("CANCELLED", "REJECTED")) {
            val id = payment("status = 'VALIDATED'")
            patch(id, target).then().statusCode(200)
            assertThat(status(id)).isEqualTo(target)
        }
    }

    @Test
    fun `the published contract declares the conflict`() {
        val spec = Yaml().load<Map<String, Any?>>(File("src/main/resources/openapi.yaml").readText())
        val responses = spec.at("paths").at("/api/v1/sepa-payments/{paymentId}/status").at("patch").at("responses")
        val schema = responses.at("409").at("content").at("application/json").at("schema")
        assertThat(schema["\$ref"]).isEqualTo("#/components/schemas/ApiError")
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.at(key: String) = checkNotNull(this[key]) { "missing $key" } as Map<String, Any?>

    private fun patch(id: UUID, target: String) = given().contentType("application/json")
        .body("""{"targetStatus":"$target","rejectReason":"TECHNICAL_ERROR"}""")
        .patch("/api/v1/sepa-payments/$id/status")

    private fun payment(columns: String): UUID {
        val id = UUID.randomUUID()
        val now = Instant.now()
        runOnSafeVertxContext {
            payments.save(
                SepaPayment(
                    id = id, idempotencyKey = "conflict-$id", type = SepaPaymentType.SCT,
                    status = SepaPaymentStatus.VALIDATED, debtorAccountId = UUID.randomUUID(),
                    debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
                    creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
                    creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
                    remittanceInfo = null, endToEndId = "conflict-$id", rejectReason = null, rejectDetail = null,
                    submittedAt = now, completedAt = null, createdAt = now, updatedAt = now,
                ),
                SepaPaymentOutboxMessage(aggregateId = id, eventType = "test.seeded", payload = "{}", createdAt = now),
            )
        }
        dataSource.connection.use { c ->
            c.createStatement().use { it.execute("UPDATE sepa_payments SET $columns WHERE payment_id = '$id'") }
        }
        return id
    }

    private fun status(id: UUID): String = dataSource.connection.use { c ->
        c.createStatement().use { statement ->
            statement.executeQuery("SELECT status FROM sepa_payments WHERE payment_id = '$id'").use {
                check(it.next())
                it.getString(1)
            }
        }
    }
}
