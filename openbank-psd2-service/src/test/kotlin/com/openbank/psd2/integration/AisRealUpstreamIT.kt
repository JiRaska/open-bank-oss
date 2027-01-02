// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.AisAccess
import com.openbank.psd2.application.port.out.AisAccessLedger
import com.openbank.psd2.application.port.out.AisPage
import com.openbank.psd2.application.port.out.AisPageOwner
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.FundsCheck
import com.openbank.psd2.application.port.out.FundsCheckLedger
import com.openbank.psd2.application.port.out.TransactionHistoryClient
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.infrastructure.client.RestAccountServiceClient
import com.openbank.psd2.infrastructure.client.RestConsentServiceClient
import com.openbank.psd2.infrastructure.client.RestTransactionHistoryClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.arc.ClientProxy
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import io.smallrye.faulttolerance.api.CircuitBreakerMaintenance
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * AIS end to end inside this service: real HTTP in, the production clients out, real PostgreSQL. Only
 * the three upstream HTTP servers and the token endpoint are replaced, so what a TPP sees for a
 * foreign, expired or exhausted consent and for an outage is what the deployed service answers.
 */
@QuarkusTest
@TestProfile(Psd2MissingHeaderStatusIT.AuthzOffProfile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_it")],
)
@QuarkusTestResource(value = AisRealUpstreamIT.Upstreams::class, restrictToAnnotatedClass = true)
class AisRealUpstreamIT {

    @Inject
    lateinit var accounts: AccountServiceClient

    @Inject
    lateinit var history: TransactionHistoryClient

    @Inject
    lateinit var consents: ConsentServiceClient

    @Inject
    lateinit var ledger: AisAccessLedger

    @Inject
    lateinit var checks: FundsCheckLedger

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var breakers: CircuitBreakerMaintenance

    /** The outage tests open the gateways' circuit breakers; the next test must not inherit that. */
    @BeforeEach
    fun freshDay() {
        breakers.resetAll()
        STATE.clear()
        sql("DELETE FROM ais_access")
    }

    @Test
    fun `the running application holds the real clients and no stub class exists`() {
        assertThat(ClientProxy.unwrap(accounts)).isInstanceOf(RestAccountServiceClient::class.java)
        assertThat(ClientProxy.unwrap(history)).isInstanceOf(RestTransactionHistoryClient::class.java)
        assertThat(ClientProxy.unwrap(consents)).isInstanceOf(RestConsentServiceClient::class.java)
        listOf("StubAccountServiceClient", "StubConsentServiceClient", "StubTransactionServiceClient").forEach {
            assertThat(runCatching { Class.forName("com.openbank.psd2.infrastructure.client.$it") }.isFailure)
                .describedAs(it).isTrue()
        }
    }

    @Test
    fun `accounts, balances and transactions come from the services that own them`() {
        read("/v1/accounts", OWN).statusCode(200)
            .body("accounts", hasSize<Any>(1)).body("accounts[0].iban", equalTo(IBAN))
        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(200)
            .body("account.iban", equalTo(IBAN))
            .body("balances[0].balanceAmount.amount", equalTo("100.50"))
        read("/v1/accounts/$ACCOUNT/transactions?bookingStatus=both", OWN).statusCode(200)
            .body("account.iban", equalTo(IBAN))
            .body("transactions.booked", hasSize<Any>(1))
    }

    @Test
    fun `account information works while payment initiation is off`() {
        // This class runs with the service's own default, which is off.
        given().header("X-TPP-ID", TPP).header("X-Request-ID", "${UUID.randomUUID()}")
            .contentType("application/json").body(PaymentUpstreams.order()).post("/v1/payments/domestic-cz")
            .then().statusCode(503).body("tppMessages[0].text", equalTo("Payment initiation is not available"))

        read("/v1/accounts", OWN).statusCode(200).body("accounts[0].iban", equalTo(IBAN))
    }

    @Test
    fun `confirmation of funds is off by default`() {
        mapOf(
            "/v1/funds-confirmations" to
                """{"account":{"iban":"$IBAN"},"instructedAmount":{"currency":"CZK","amount":1.00}}""",
            "/v2/consents/confirmation-of-funds" to """{"account":{"iban":"$IBAN"}}""",
        ).forEach { (path, body) ->
            given().header("X-TPP-ID", TPP).header("X-Request-ID", "${UUID.randomUUID()}").header("Consent-ID", OWN)
                .contentType("application/json").body(body).post(path)
                .then().statusCode(503).body("tppMessages[0].text", equalTo("Confirmation of funds is not available"))
        }
    }

    @Test
    fun `another TPP's consent and an account outside the consent are refused alike`() {
        read("/v1/accounts/$ACCOUNT/balances", FOREIGN).statusCode(401)
            .body("tppMessages[0].code", equalTo("CONSENT_INVALID"))
        read("/v1/accounts/$OUTSIDE/balances", OWN).statusCode(401)
            .body("tppMessages[0].code", equalTo("CONSENT_INVALID"))
    }

    @Test
    fun `an expired consent is refused as expired`() {
        read("/v1/accounts/$ACCOUNT/balances", EXPIRED).statusCode(401)
            .body("tppMessages[0].code", equalTo("CONSENT_EXPIRED"))
    }

    @Test
    fun `the fifth unattended read is refused, one with the PSU present is not`() {
        repeat(4) { read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(200) }

        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(429)
            .body("tppMessages[0].code", equalTo("ACCESS_EXCEEDED"))
        // Both flavours of the API share one allowance.
        read("/open-banking/v2/accounts/$ACCOUNT/balances", OWN).statusCode(429)
        read("/v1/accounts/$ACCOUNT/balances", OWN, psuIp = "192.0.2.10").statusCode(200)
        read("/v1/accounts", OWN).statusCode(200)

        sql("UPDATE ais_access SET accessed_at = accessed_at - INTERVAL '25 hours'")
        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(200)
    }

    @Test
    fun `a malformed PSU address is a 400 and no exemption`() {
        listOf("x", "1", "localhost").forEach {
            read("/v1/accounts/$ACCOUNT/balances", OWN, psuIp = it).statusCode(400)
                .body("tppMessages[0].code", equalTo("FORMAT_ERROR"))
        }
        assertThat(count("SELECT count(*) FROM ais_access")).isZero()
    }

    @Test
    fun `reads with the PSU present stop at their own ceiling`() {
        sql(
            """INSERT INTO ais_access (id, consent_id, tpp_id, resource, psu_present, accessed_at)
               SELECT gen_random_uuid(), '$OWN', '$TPP', 'balances:$ACCOUNT', true, now()
               FROM generate_series(1, 100)""",
        )

        read("/v1/accounts/$ACCOUNT/balances", OWN, psuIp = "192.0.2.10").statusCode(429)
        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(200)
    }

    @Test
    fun `an outage is a 503 that costs no access, never an empty answer`() {
        STATE["down"] = "true"
        listOf("/v1/accounts", "/v1/accounts/$ACCOUNT/balances", "/v1/accounts/$ACCOUNT/transactions").forEach {
            read(it, OWN).statusCode(503).body("tppMessages[0].code", equalTo("SERVICE_UNAVAILABLE"))
        }

        assertThat(count("SELECT count(*) FROM ais_access")).isZero()
    }

    @Test
    fun `an open circuit breaker is the same neutral 503, without asking the upstream`() {
        STATE["down"] = "true"
        // Each read is three attempts and the breaker opens on the tenth.
        repeat(4) { read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(503) }
        STATE.clear()

        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(503)
            .body("tppMessages[0].code", equalTo("SERVICE_UNAVAILABLE"))
        assertThat(STATE).doesNotContainKey("data.read")
        assertThat(count("SELECT count(*) FROM ais_access")).isZero()

        // The upstream was healthy all along: only the breaker stood in the way.
        breakers.resetAll()
        read("/v1/accounts/$ACCOUNT/balances", OWN).statusCode(200)
    }

    @Test
    fun `twenty simultaneous reads still take exactly four accesses`(): Unit = runBlocking {
        val access = AisAccess(UUID.randomUUID(), TPP, "accounts", psuPresent = false)

        val granted = (1..20).map { async(Dispatchers.IO) { ledger.tryRecord(access, 4) } }.awaitAll()

        assertThat(granted.filterNotNull()).hasSize(4)
        ledger.release(granted.filterNotNull().first())
        assertThat(ledger.tryRecord(access, 4)).isNotNull()
        assertThat(ledger.tryRecord(access, 4)).isNull()
        assertThat(ledger.tryRecord(access.copy(resource = "balances:x"), 4)).isNotNull()
    }

    private val page = AisPage(
        AisPageOwner(UUID.randomUUID(), TPP, UUID.randomUUID()),
        TransactionWindow(
            dateFrom = LocalDate.of(2026, 1, 1),
            dateTo = null,
            bookingStatus = BookingStatus.BOTH,
            limit = 10,
            offset = 10,
            notAfter = Instant.parse("2026-01-15T09:00:00.123456Z"),
        ),
    )

    @Test
    fun `a cursor opens only for its own consent, TPP and account`(): Unit = runBlocking {
        val cursor = ledger.openPage(page)

        listOf(
            page.owner.copy(consentId = UUID.randomUUID()),
            page.owner.copy(tppId = "PSDCZ-CNB-ITOTHER"),
            page.owner.copy(accountId = UUID.randomUUID()),
        ).forEach { assertThat(ledger.claimPage(cursor, it)).isNull() }

        // The refused attempts did not spend it.
        assertThat(ledger.claimPage(cursor, page.owner)?.window).isEqualTo(page.window)
    }

    @Test
    fun `twenty simultaneous uses of one cursor open it exactly once`(): Unit = runBlocking {
        val cursor = ledger.openPage(page)

        val opened = (1..20).map { async(Dispatchers.IO) { ledger.claimPage(cursor, page.owner) } }.awaitAll()

        assertThat(opened.filterNotNull()).hasSize(1)
        assertThat(ledger.claimPage(cursor, page.owner)).isNull()
    }

    @Test
    fun `neither paging nor giving a cursor back extends the list`(): Unit = runBlocking {
        val first = ledger.openPage(page)
        val claimed = checkNotNull(ledger.claimPage(first, page.owner))
        ledger.restorePage(first, claimed)
        assertThat(ledger.claimPage(first, page.owner)).isEqualTo(claimed)

        val second = ledger.openPage(claimed)
        assertThat(ledger.claimPage(second, page.owner)?.expiresAt).isEqualTo(claimed.expiresAt)

        val expired = ledger.openPage(claimed.copy(expiresAt = claimed.expiresAt?.minusMinutes(16)))
        assertThat(ledger.claimPage(expired, page.owner)).isNull()
    }

    @Test
    fun `an expired cursor of another consent is purged when a list continues`(): Unit = runBlocking {
        val cursor = ledger.openPage(page)
        val live = ledger.openPage(page)
        sql("UPDATE ais_transaction_page SET expires_at = now() - INTERVAL '1 second' WHERE cursor = '$cursor'")

        ledger.openPage(page.copy(owner = page.owner.copy(consentId = UUID.randomUUID())))

        assertThat(count("SELECT count(*) FROM ais_transaction_page WHERE cursor = '$cursor'")).isZero()
        assertThat(count("SELECT count(*) FROM ais_transaction_page WHERE cursor = '$live'")).isEqualTo(1)
    }

    @Test
    fun `a used cursor is refused over HTTP`() {
        val next = read("/v1/accounts/$ACCOUNT/transactions?limit=1", OWN).statusCode(200)
            .extract().body().asString().substringAfter("afterCursor=").take(36)

        read("/v1/accounts/$ACCOUNT/transactions?afterCursor=$next", OWN).statusCode(200)
        read("/v1/accounts/$ACCOUNT/transactions?afterCursor=$next", OWN).statusCode(400)
            .body("tppMessages[0].code", equalTo("FORMAT_ERROR"))
    }

    /** The deletion job is off here, so only the next question can start the window again. */
    @Test
    fun `a question after 24 hours starts a new window of funds questions`(): Unit = runBlocking {
        val check = FundsCheck(UUID.randomUUID(), TPP, BigDecimal.TEN)
        repeat(2) { assertThat(checks.ask(check)).isTrue() }
        assertThat(checks.answer(check, covered = false)).isTrue()
        sql("UPDATE funds_check_window SET window_start = window_start - INTERVAL '25 hours'")

        assertThat(checks.ask(check)).isTrue()

        val restarted = "SELECT count(*) FROM funds_check_window WHERE consent_id = '${check.consentId}' " +
            "AND window_start > now() - INTERVAL '1 minute' AND questions = 1 " +
            "AND narrowing_refusals = 0 AND lowest_refused IS NULL"
        assertThat(count(restarted)).isEqualTo(1)
    }

    private fun read(path: String, consent: String, psuIp: String? = null): ValidatableResponse = given()
        .header("X-TPP-ID", TPP)
        .header("Consent-ID", consent)
        .header("X-Request-ID", "${UUID.randomUUID()}")
        .apply { psuIp?.let { header("PSU-IP-Address", it) } }
        .get(path)
        .then()

    private fun sql(statement: String) {
        dataSource.connection.use { it.createStatement().use { s -> s.executeUpdate(statement) } }
    }

    /** Closing the connection closes its statement and rows. */
    private fun count(query: String): Int = dataSource.connection.use { connection ->
        val rows = connection.createStatement().executeQuery(query)
        check(rows.next()) { "no row for: $query" }
        rows.getInt(1)
    }

    /** consent-, account- and transaction-service and the token endpoint, on one loopback port. */
    open class Upstreams : QuarkusTestResourceLifecycleManager {
        private var server: HttpServer? = null

        override fun start(): Map<String, String> {
            val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val base = "http://127.0.0.1:${http.address.port}"
            http.createContext("/") { exchange -> reply(exchange, answer(base, exchange.requestURI.path)) }
            // Accounts and transactions can be taken down; consent-service keeps answering.
            http.createContext("/api/v1/accounts") { exchange -> replyData(exchange, base) }
            http.createContext("/api/v1/transactions") { exchange -> replyData(exchange, base) }
            http.start()
            server = http
            return mapOf(
                "quarkus.rest-client.consent-service.url" to base,
                "quarkus.rest-client.account-service.url" to base,
                "quarkus.rest-client.transaction-service.url" to base,
                "quarkus.oidc-client.auth-server-url" to "$base/realms/openbank",
                "quarkus.oidc-client.m2m.auth-server-url" to "$base/realms/openbank",
            )
        }

        override fun stop() {
            server?.stop(0)
        }

        private fun replyData(exchange: HttpExchange, base: String) {
            STATE["data.read"] = "true"
            reply(exchange, answer(base, exchange.requestURI.path), down = "down" in STATE)
        }

        private fun reply(exchange: HttpExchange, body: String?, down: Boolean = false) {
            exchange.requestBody.readAllBytes()
            val status = when {
                down -> 503
                body == null -> 404
                else -> 200
            }
            val bytes = (body ?: "{}").toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        private fun answer(base: String, path: String): String? = when {
            path.endsWith("/.well-known/openid-configuration") ->
                """{"issuer":"$base/realms/openbank","token_endpoint":"$base/realms/openbank/token"}"""
            path.endsWith("/token") -> """{"access_token":"it-token","token_type":"Bearer","expires_in":300}"""
            path.endsWith("/validate") -> """{"valid":true}"""
            path == "/api/v1/consents/$OWN" -> consent(OWN, TPP, "2099-01-01T00:00:00Z")
            path == "/api/v1/consents/$FOREIGN" -> consent(FOREIGN, "SOMEBODY-ELSE", "2099-01-01T00:00:00Z")
            path == "/api/v1/consents/$EXPIRED" -> consent(EXPIRED, TPP, "2020-01-01T00:00:00Z")
            path == "/api/v1/accounts/$ACCOUNT" || path.endsWith("/$IBAN") -> account(ACCOUNT, IBAN)
            path == "/api/v1/accounts/$OUTSIDE" -> account(OUTSIDE, "CZ0000000000000000000001")
            path == "/api/v1/accounts/$ACCOUNT/balance" ->
                """{"accountId":"$ACCOUNT","currentBalance":100.50,"availableBalance":80.25,"currencyCode":"CZK"}"""
            path == "/api/v1/transactions/search" ->
                """{"data":[{"id":"$OUTSIDE","status":"COMPLETED","targetAccountId":"$ACCOUNT","amount":5.00,
                    "currencyCode":"CZK","bookingDate":"2026-01-15",
                    "initiatedAt":"2026-01-15T09:00:00Z"}],"count":1,"limit":50,"offset":0}"""
            else -> null
        }

        private fun consent(id: String, grantee: String, validTo: String) =
            """{"id":"$id","partyId":"$PARTY","granteeId":"$grantee","granteeType":"TPP","status":"ACTIVE",
                "scopes":["ACCOUNTS_READ","BALANCES_READ","TRANSACTIONS_READ"],"accountIbans":["$IBAN"],
                "validTo":"$validTo"}"""

        private fun account(id: String, iban: String) =
            """{"id":"$id","accountNumber":"$iban","partyId":"$PARTY","currencyCode":"CZK",
                "accountType":"CURRENT","status":"ACTIVE"}"""
    }

    companion object {
        const val TPP = FakeTppRegistryRestClient.AUTHORIZED_TPP
        const val IBAN = "CZ6508000000192000145399"
        const val PARTY = "a0000000-0000-4000-8000-000000000001"
        const val ACCOUNT = "a0000000-0000-4000-8000-000000000002"
        const val OUTSIDE = "a0000000-0000-4000-8000-000000000003"
        const val OWN = "c0000000-0000-4000-8000-000000000001"
        const val FOREIGN = "c0000000-0000-4000-8000-000000000002"
        const val EXPIRED = "c0000000-0000-4000-8000-000000000003"

        /** `down` takes accounts and transactions away; `data.read` says that a request reached them. */
        val STATE = JvmTestState("ais")
    }
}
