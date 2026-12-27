// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.domestic.application.workflow.PaymentHoldPolicy
import com.openbank.libs.domain.account.IbanCheckDigits
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.math.BigDecimal
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

private const val PAYMENT_OPERATOR = "00000000-0000-0000-0000-000000000099"
private const val PAYMENT_OPERATOR_PERSON = "person-payment-operator"

/**
 * The rail and AML write and dispatch their own outboxes on one Kafka broker. No test publishes a
 * hold or a decision. Screening and scheme calls are fixtures, and the domestic Temporal worker
 * uses the test server so a 48-hour hold can expire during the test.
 */
@QuarkusTest
@TestProfile(PaymentHoldAmlJourneyIT.Profile::class)
@TestSecurity(user = PAYMENT_OPERATOR, roles = ["ROLE_PAYMENTS", "ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = PAYMENT_OPERATOR),
        Claim(key = "preferred_username", value = PAYMENT_OPERATOR),
        Claim(key = "person_id", value = PAYMENT_OPERATOR_PERSON),
    ],
)
@Timeout(120)
class PaymentHoldAmlJourneyIT {
    class Profile : QuarkusTestProfile {
        // Other domestic test resources replace events-out with an in-memory connector.
        override fun disableGlobalTestResources() = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(PaymentHoldAmlResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> =
            PaymentAdmissionJourneyIT.Profile().getConfigOverrides() + mapOf(
                "quarkus.scheduler.enabled" to "true",
                "openbank.outbox.dispatch-enabled" to "true",
                "openbank.outbox.poll-interval" to "1s",
                "openbank.outbox.initial-delay" to "1s",
            )

        override fun getEnabledAlternatives(): Set<Class<*>> =
            PaymentAdmissionJourneyIT.Profile().getEnabledAlternatives()
    }

    @Inject
    lateinit var world: AdmissionWorld

    @Inject
    lateinit var runtime: AdmissionJourneyRuntime

    @Inject
    lateinit var dataSource: DataSource

    @ConfigProperty(name = "openbank.test.aml.url")
    lateinit var amlUrl: String

    @ConfigProperty(name = "openbank.test.aml.proposer")
    lateinit var proposer: String

    @ConfigProperty(name = "openbank.test.aml.confirmer")
    lateinit var confirmer: String

    @ConfigProperty(name = "quarkus.datasource.jdbc.url")
    lateinit var jdbcUrl: String

    @ConfigProperty(name = "quarkus.datasource.username")
    lateinit var dbUser: String

    @ConfigProperty(name = "quarkus.datasource.password")
    lateinit var dbPassword: String

    @Test
    fun `a cleared payment submits once when a secondary CZK pocket reaches the exact amount`() {
        val account = seedAccount("08000000001234567899", BigDecimal.ZERO, primaryCurrency = "EUR")
        val payment = submitAdmissionPayment(debtorAccountId = account, creditorName = "REVIEW Holdings")
        val caseId = awaitCase(payment)
        assertThat(world.submissions(payment)).isZero()

        setFunds(account, booked = BigDecimal("1234.56"), available = BigDecimal("1234.56"))
        assertThat(decide(caseId, "CLEAR")).isEqualTo("CLEARED")

        await("payment $payment to settle") { paymentStatus(payment) == "SETTLED" }
        assertThat(world.submissions(payment)).isEqualTo(1)
        assertThat(cases(payment)).hasSize(1)
    }

    @Test
    fun `one AML case is cleared after funds drop below the payment amount and never submits`() {
        val account = seedAccount("08000000001234567880", BigDecimal("1234.55"), primaryCurrency = "EUR")
        val payment = submitAdmissionPayment(debtorAccountId = account, creditorName = "REVIEW Holdings")
        val caseId = awaitCase(payment)
        assertThat(world.submissions(payment)).isZero()

        setFunds(account, booked = BigDecimal("2000"), available = BigDecimal("1234.55"))
        assertThat(decide(caseId, "CLEAR")).isEqualTo("CLEARED")

        await("payment $payment to reject") { paymentStatus(payment) == "REJECTED" }
        assertThat(paymentColumn(payment, "reject_reason")).isEqualTo("INSUFFICIENT_FUNDS")
        assertThat(world.submissions(payment)).isZero()
        assertThat(cases(payment)).hasSize(1)
    }

    @Test
    fun `one AML case is blocked by two analysts and its payment never submits`() {
        val payment = submitAdmissionPayment(creditorName = "REVIEW Holdings")
        val caseId = awaitCase(payment)

        assertThat(decide(caseId, "BLOCK")).isEqualTo("BLOCKED")

        await("payment $payment to reject") { paymentStatus(payment) == "REJECTED" }
        assertThat(world.submissions(payment)).isZero()
        assertThat(cases(payment)).hasSize(1)
    }

    @Test
    fun `one undecided AML case leaves its payment to expire without scheme submission`() {
        val payment = submitAdmissionPayment(creditorName = "REVIEW Holdings")
        awaitCase(payment)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE domestic_payments SET held_at = now() - interval '49 hours' WHERE payment_id = ?",
            ).use { statement ->
                statement.setObject(1, payment)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
        runtime.advance(PaymentHoldPolicy.HOLD_CHECK_INTERVAL.plusMinutes(1))

        await("payment $payment to expire") { paymentStatus(payment) == "REJECTED" }
        assertThat(world.submissions(payment)).isZero()
        assertThat(cases(payment).single()["status"]).isEqualTo("UNDER_REVIEW")
    }

    private fun seedAccount(bban: String, available: BigDecimal, primaryCurrency: String = "CZK"): UUID {
        val account = UUID.randomUUID()
        connection("account").use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO accounts (id, account_number, account_type, party_id, product_id, currency_code)
                VALUES (?, ?, 'CURRENT', ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, account)
                statement.setString(2, IbanCheckDigits.build("CZ", bban).value)
                statement.setObject(3, UUID.randomUUID())
                statement.setObject(4, UUID.randomUUID())
                statement.setString(5, primaryCurrency)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
            if (primaryCurrency != "CZK") {
                connection.prepareStatement(
                    """
                    INSERT INTO account_pockets (account_id, currency_code, is_primary)
                    VALUES (?, ?, true), (?, 'CZK', false)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, account)
                    statement.setString(2, primaryCurrency)
                    statement.setObject(3, account)
                    assertThat(statement.executeUpdate()).isEqualTo(2)
                }
            }
        }
        connection("balance").use { connection ->
            connection.prepareStatement(
                "INSERT INTO balances (account_id, currency, booked_amount, available_amount) VALUES (?, 'CZK', ?, ?)",
            ).use { statement ->
                statement.setObject(1, account)
                statement.setBigDecimal(2, available)
                statement.setBigDecimal(3, available)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
            if (primaryCurrency != "CZK") {
                connection.prepareStatement(
                    """
                    INSERT INTO balances (account_id, currency, booked_amount, available_amount)
                    VALUES (?, ?, 2000, 2000)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, account)
                    statement.setString(2, primaryCurrency)
                    assertThat(statement.executeUpdate()).isEqualTo(1)
                }
            }
        }
        return account
    }

    private fun setFunds(account: UUID, booked: BigDecimal, available: BigDecimal) {
        connection("balance").use { connection ->
            connection.prepareStatement(
                """
                UPDATE balances SET booked_amount = ?, available_amount = ?, updated_at = now()
                WHERE account_id = ? AND currency = 'CZK'
                """.trimIndent(),
            ).use { statement ->
                statement.setBigDecimal(1, booked)
                statement.setBigDecimal(2, available)
                statement.setObject(3, account)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun connection(service: String) =
        DriverManager.getConnection(jdbcUrl.substringBeforeLast('/') + "/${service}_hold_e2e", dbUser, dbPassword)

    private fun awaitCase(payment: UUID): String {
        await("the AML case for held payment $payment") { cases(payment).size == 1 }
        assertThat(paymentStatus(payment)).isEqualTo("HELD")
        val case = cases(payment).single()
        assertThat(case["status"]).isEqualTo("UNDER_REVIEW")
        assertThat(case["alertCode"]).isEqualTo("PAYMENT_HELD")
        assertThat(heldEventCreator(payment)).isEqualTo(PAYMENT_OPERATOR to PAYMENT_OPERATOR_PERSON)
        return case.getValue("id")
    }

    /** Account and person as the stored `PAYMENT_HELD` event names them. */
    private fun heldEventCreator(payment: UUID): Pair<String?, String?>? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT payload FROM domestic_payment_outbox WHERE aggregate_id = ? AND event_type = 'domestic.payment.held'",
        ).use { statement ->
            statement.setObject(1, payment)
            statement.executeQuery().use { rows -> rows.takeIf(ResultSet::next)?.getString("payload") }
        }
    }?.let(JsonPath::from)?.let { it.getString("initiatedBy") to it.getString("initiatorPersonId") }

    private fun cases(payment: UUID): List<Map<String, String>> =
        given().baseUri(amlUrl).auth().oauth2(proposer).get("/api/v1/aml/cases")
            .then().statusCode(200).extract().jsonPath().getList<Map<String, String>>("")
            .filter { it["idempotencyKey"] == PaymentHoldPolicy.caseKey(payment) }

    private fun decide(caseId: String, outcome: String): String {
        val path = "/api/v1/aml/cases/$caseId/hold-decision"
        val decision = mapOf("outcome" to outcome, "reason" to "Synthetic AML case review")
        given().baseUri(amlUrl).auth().oauth2(proposer).contentType("application/json").body(decision)
            .post("$path/proposal").then().log().ifValidationFails().statusCode(201)
        return given().baseUri(amlUrl).auth().oauth2(confirmer).contentType("application/json").body(decision)
            .post("$path/confirmation").then().log().ifValidationFails().statusCode(200).extract().path("status")
    }

    private fun paymentStatus(payment: UUID): String? = paymentColumn(payment, "status")

    private fun paymentColumn(payment: UUID, column: String): String? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT status, reject_reason FROM domestic_payments WHERE payment_id = ?",
        ).use { statement ->
            statement.setObject(1, payment)
            statement.executeQuery().use { rows -> rows.takeIf(ResultSet::next)?.getString(column) }
        }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("Timed out waiting for $description")
    }
}
