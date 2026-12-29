// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Payment limit reservations over real HTTP and a real Postgres, where the account row lock lives.
 * The limits come from the test application.properties: 3 000 CZK per payment, 5 000 CZK per day.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
@TestSecurity(user = "00000000-0000-0000-0000-0000000000aa", roles = ["ROLE_API", "ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "00000000-0000-0000-0000-0000000000aa"),
        Claim(key = "azp", value = "openbank-domestic-payment"),
        Claim(key = "preferred_username", value = "service-account-openbank-domestic-payment"),
    ],
)
class PaymentLimitReservationIT {

    @Test
    fun `missing or mismatched keys never reserve or settle money`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        val path = "/api/v1/accounts/$account/payment-limit-reservations"
        val body = """{"paymentId":"$payment","amount":10,"currency":"CZK"}"""
        RestAssured.given().contentType("application/json").body(body).post(path).then().statusCode(400)
        RestAssured.given().contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString())
            .body(body).post(path).then().statusCode(400)
        assertThat(reserve(account, payment, "10.00").statusCode).isEqualTo(201)
        RestAssured.given().post("$path/$payment/release").then().statusCode(400)
        RestAssured.given().header("Idempotency-Key", UUID.randomUUID().toString())
            .post("$path/$payment/confirm").then().statusCode(400)
        assertThat(settle(account, payment, "release").statusCode).isEqualTo(200)
    }

    @Test
    fun `a queued reservation reads the clock after the account lock and replays its timestamp`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        val pool = Executors.newSingleThreadExecutor()
        try {
            jdbc { blocker ->
                blocker.autoCommit = false
                blocker.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR UPDATE").use { lock ->
                    lock.setObject(1, account)
                    lock.executeQuery().use { rows -> assertThat(rows.next()).isTrue() }
                }
                val queued = pool.submit<Response> { reserve(account, payment, "1.00") }
                val waitingAt = try {
                    waitForBlockedRequest(blocker)
                    Instant.now().truncatedTo(ChronoUnit.MICROS)
                } finally {
                    blocker.rollback()
                }
                val first = queued.get(30, TimeUnit.SECONDS)
                assertThat(first.statusCode).isEqualTo(201)
                assertThat(first.header("X-Idempotency-Replayed")).isEqualTo("false")
                val stamp = first.jsonPath().getString("reservedAt")
                assertThat(Instant.parse(stamp)).isAfterOrEqualTo(waitingAt)

                val replay = reserve(account, payment, "1.00")
                assertThat(replay.statusCode).isEqualTo(201)
                assertThat(replay.header("X-Idempotency-Replayed")).isEqualTo("true")
                assertThat(replay.jsonPath().getString("reservedAt")).isEqualTo(stamp)
                assertThat(rows(account)).isEqualTo(1)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `racing reservations that only fit one at a time do not all succeed`() {
        val account = openAccount()
        val statuses = race(CALLERS) { reserve(account, UUID.randomUUID(), "3000.00").statusCode }

        assertThat(statuses.count { it == 201 }).isEqualTo(1)
        assertThat(statuses.filter { it != 201 }).containsOnly(422)
        assertThat(rows(account)).isEqualTo(1)
    }

    @Test
    fun `racing retries of one payment take the amount once`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        val answers = race(CALLERS) { reserve(account, payment, "3000.00") }

        assertThat(answers.map { it.statusCode }).containsOnly(201)
        assertThat(answers.map { it.jsonPath().getString("reservedAt") }.toSet()).hasSize(1)
        assertThat(answers.count { it.header("X-Idempotency-Replayed") == "false" }).isEqualTo(1)
        assertThat(rows(account)).isEqualTo(1)
        assertThat(reserve(account, UUID.randomUUID(), "2000.00").statusCode).isEqualTo(201)
    }

    @Test
    fun `a payment id reused with other content is refused`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        assertThat(reserve(account, payment, "100.00").statusCode).isEqualTo(201)

        assertCode(reserve(account, payment, "100.01"), 409, "PAYMENT_LIMIT_KEY_REUSED")
        assertCode(reserve(openAccount(), payment, "100.00"), 409, "PAYMENT_LIMIT_KEY_REUSED")
    }

    @Test
    fun `each limit refuses with its own code and stores nothing`() {
        val account = openAccount()

        assertCode(reserve(account, UUID.randomUUID(), "3000.01"), 422, "PAYMENT_LIMIT_PER_PAYMENT")
        assertCode(reserve(account, UUID.randomUUID(), "10.00", "EUR"), 422, "PAYMENT_LIMIT_CURRENCY")
        assertThat(rows(account)).isZero()
        assertThat(reserve(account, UUID.randomUUID(), "3000.00").statusCode).isEqualTo(201)
        assertCode(reserve(account, UUID.randomUUID(), "2000.01"), 422, "PAYMENT_LIMIT_PER_DAY")
        assertCode(reserve(openAccount("EUR"), UUID.randomUUID(), "1.00", "EUR"), 503, "PAYMENT_LIMIT_NOT_CONFIGURED")
        assertThat(reserve(UUID.randomUUID(), UUID.randomUUID(), "1.00").statusCode).isEqualTo(404)
    }

    @Test
    fun `release gives the amount back and the payment may not use it again`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        reserve(account, payment, "3000.00")
        assertThat(reserve(account, UUID.randomUUID(), "3000.00").statusCode).isEqualTo(422)

        assertThat(settle(account, payment, "release").jsonPath().getString("state")).isEqualTo("RELEASED")
        assertThat(settle(account, payment, "release").statusCode).isEqualTo(200)
        assertCode(settle(account, payment, "confirm"), 409, "PAYMENT_LIMIT_RESERVATION_SETTLED")
        assertCode(reserve(account, payment, "3000.00"), 409, "PAYMENT_LIMIT_RESERVATION_RELEASED")
        assertThat(reserve(account, UUID.randomUUID(), "3000.00").statusCode).isEqualTo(201)
    }

    @Test
    fun `a confirmed amount stays used and only its own account can settle it`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        reserve(account, payment, "3000.00")

        assertThat(settle(openAccount(), payment, "release").statusCode).isEqualTo(404)
        assertThat(settle(account, payment, "confirm").jsonPath().getString("state")).isEqualTo("CONFIRMED")
        assertCode(settle(account, payment, "release"), 409, "PAYMENT_LIMIT_RESERVATION_SETTLED")
        assertCode(reserve(account, UUID.randomUUID(), "2000.01"), 422, "PAYMENT_LIMIT_PER_DAY")
    }

    @Test
    fun `one rail cannot settle or replay the reservation of another`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        reserve(account, payment, "3000.00")
        jdbc { connection ->
            connection.prepareStatement(
                "update account_payment_limit_reservations set reserved_by = 'another-rail' where payment_id = ?",
            ).use {
                it.setObject(1, payment)
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }

        assertCode(settle(account, payment, "release"), 404, "PAYMENT_LIMIT_RESERVATION_NOT_FOUND")
        assertCode(reserve(account, payment, "3000.00"), 409, "PAYMENT_LIMIT_KEY_REUSED")
        assertCode(reserve(account, UUID.randomUUID(), "2000.01"), 422, "PAYMENT_LIMIT_PER_DAY")
    }

    @Test
    fun `yesterday's reservations do not count today`() {
        val account = openAccount()
        val payment = UUID.randomUUID()
        reserve(account, payment, "3000.00")
        jdbc { connection ->
            connection.prepareStatement(
                "update account_payment_limit_reservations set reserved_at = reserved_at - interval '1 day' " +
                    "where payment_id = ?",
            ).use {
                it.setObject(1, payment)
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
        assertThat(reserve(account, UUID.randomUUID(), "3000.00").statusCode).isEqualTo(201)
    }

    @Test
    @TestSecurity(authorizationEnabled = true)
    fun `a caller without identity is refused`() {
        assertThat(reserve(UUID.randomUUID(), UUID.randomUUID(), "1.00").statusCode).isEqualTo(401)
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-0000000000bb", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    fun `staff cannot reserve or settle`() {
        assertThat(reserve(UUID.randomUUID(), UUID.randomUUID(), "1.00").statusCode).isEqualTo(403)
        assertThat(settle(UUID.randomUUID(), UUID.randomUUID(), "release").statusCode).isEqualTo(403)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "00000000-0000-0000-0000-0000000000aa"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "operator"),
        ],
    )
    fun `an operator with API access is not a payment rail`() {
        assertRailDenied()
    }

    @Test
    @TestSecurity(user = "service-account-openbank-domestic-payment", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "00000000-0000-0000-0000-0000000000aa"),
            Claim(key = "azp", value = "openbank-unrelated"),
            Claim(key = "preferred_username", value = "service-account-openbank-domestic-payment"),
        ],
    )
    fun `a different client cannot claim the rail username`() {
        assertRailDenied()
    }

    private fun assertRailDenied() {
        val account = UUID.randomUUID()
        val payment = UUID.randomUUID()
        assertThat(reserve(account, payment, "1.00").statusCode).isEqualTo(403)
        assertThat(settle(account, payment, "confirm").statusCode).isEqualTo(403)
        assertThat(settle(account, payment, "release").statusCode).isEqualTo(403)
    }

    private fun openAccount(currency: String = "CZK"): UUID = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .body(
            """{"partyId":"${UUID.randomUUID()}","productId":"${if (currency == "EUR") EUR_PRODUCT else CZK_PRODUCT}",
                "accountType":"CURRENT","currencyCode":"$currency","legalName":"Payment Limit IT s.r.o."}""",
        )
        .post("/api/v1/accounts")
        .then().statusCode(201)
        .extract().jsonPath().getUUID("id")

    private fun reserve(account: UUID, payment: UUID, amount: String, currency: String = "CZK"): Response =
        RestAssured.given()
            .contentType("application/json")
            .header("Idempotency-Key", payment.toString())
            .body("""{"paymentId":"$payment","amount":$amount,"currency":"$currency"}""")
            .post("/api/v1/accounts/$account/payment-limit-reservations")

    private fun settle(account: UUID, payment: UUID, how: String): Response = RestAssured.given()
        .header("Idempotency-Key", payment.toString())
        .post("/api/v1/accounts/$account/payment-limit-reservations/$payment/$how")

    private fun assertCode(response: Response, status: Int, code: String) {
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(status)
        assertThat(response.jsonPath().getString("code")).isEqualTo(code)
    }

    private fun waitForBlockedRequest(blocker: java.sql.Connection) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val query =
            "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))"
        blocker.prepareStatement(query).use { waiting ->
            while (System.nanoTime() < deadline) {
                val blocked = waiting.executeQuery().use { result -> result.next() && result.getBoolean(1) }
                if (blocked) return
                Thread.sleep(25)
            }
        }
        error("the reservation did not wait for the account row lock")
    }

    private fun rows(account: UUID): Int = jdbc { connection ->
        connection.prepareStatement(
            "select count(*) from account_payment_limit_reservations where account_id = ?",
        ).use {
            it.setObject(1, account)
            it.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private fun <T> jdbc(block: (java.sql.Connection) -> T): T {
        val config = ConfigProvider.getConfig()
        fun value(key: String) = config.getValue("quarkus.datasource.$key", String::class.java)
        return DriverManager.getConnection(value("jdbc.url"), value("username"), value("password")).use(block)
    }

    private fun <T> race(callers: Int, call: () -> T): List<T> {
        val barrier = CyclicBarrier(callers)
        val pool = Executors.newFixedThreadPool(callers)
        try {
            return (1..callers).map {
                pool.submit<T> {
                    barrier.await(30, TimeUnit.SECONDS)
                    call()
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val CALLERS = 6

        // TestProductCatalogPort serves the first in CZK and the second in EUR.
        const val CZK_PRODUCT = "00000000-2222-0000-0000-000000000001"
        const val EUR_PRODUCT = "00000000-2222-0000-0000-000000000002"
    }
}
