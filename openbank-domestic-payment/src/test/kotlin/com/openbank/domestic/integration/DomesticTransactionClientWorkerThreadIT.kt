// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.clients.transaction.TransactionCompletionUncertainException
import com.openbank.domestic.application.port.out.SettlementOutcome
import com.openbank.domestic.application.port.out.SettlementUnavailableException
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.client.SettlementAdapter
import com.openbank.libs.domain.money.Money
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.vertx.core.Vertx
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #13224: domestic-payment's settlement runs on a Temporal activity thread, which carries no Vert.x
 * context, and used to mint the bearer by hand because the OIDC client filter was believed to lose it
 * there. This drives the REAL generated client, the REAL named `m2m` oidc-client (against a stub token
 * endpoint) and the REAL adapter from a plain non-Vert.x thread, through the same wrapper every activity
 * uses (`DomesticPaymentActivitiesImpl.vtx` = `runOnSafeVertxContext`), and asserts what
 * reaches the wire: the m2m bearer, minted by the filter. It also drives real HTTP 409 / 202 / non-final /
 * mismatched answers through the real Quarkus client (#13217, #13225), and the in-house payee lookup
 * through the real account-service client (#19345).
 */
@QuarkusTest
@TestProfile(DomesticTransactionClientWorkerThreadIT.OidcEnabled::class)
@QuarkusTestResource(DomesticPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
)
class DomesticTransactionClientWorkerThreadIT {

    /** Enables the oidc-client (off in %test) against the stub. */
    class OidcEnabled : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf("quarkus.oidc-client.enabled" to "true")

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> =
            listOf(QuarkusTestProfile.TestResourceEntry(Stub::class.java))
    }

    class Stub : QuarkusTestResourceLifecycleManager {
        private var server: HttpServer? = null
        private val workers = Executors.newCachedThreadPool()

        override fun start(): Map<String, String> {
            val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            http.createContext("/token") { exchange ->
                exchange.requestBody.readAllBytes()
                val bytes = """{"access_token":"$M2M_TOKEN","token_type":"Bearer","expires_in":300}"""
                    .toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
                exchange.close()
            }
            http.createContext("/api/v1/transactions") { exchange ->
                bookings += String(exchange.requestBody.readAllBytes())
                authorizations += exchange.requestHeaders.getFirst("Authorization") ?: "<none>"
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
                exchange.close()
            }
            http.createContext("/api/v1/accounts/iban/") { exchange ->
                accountLookups += exchange.requestURI.path.substringAfterLast('/')
                accountAnswer(exchange)
                exchange.close()
            }
            // Not the default single dispatcher thread: one test keeps a lookup waiting.
            http.executor = workers
            http.start()
            server = http
            val base = "http://127.0.0.1:${http.address.port}"
            return listOf("", "m2m.").flatMap { client ->
                listOf(
                    "quarkus.oidc-client.${client}auth-server-url" to base,
                    "quarkus.oidc-client.${client}discovery-enabled" to "false",
                    "quarkus.oidc-client.${client}token-path" to "/token",
                )
            }.toMap() + mapOf(
                "quarkus.rest-client.transaction-service.url" to base,
                "quarkus.rest-client.account-service.url" to base,
            )
        }

        override fun stop() {
            server?.stop(0)
            workers.shutdownNow()
        }

        companion object {
            const val M2M_TOKEN = "stub-m2m-token"
            val authorizations = CopyOnWriteArrayList<String>()

            @Volatile var status = 201

            @Volatile var body = "{}"

            /** The JSON bodies of the booking requests that reached transaction-service. */
            val bookings = CopyOnWriteArrayList<String>()
            val accountLookups = CopyOnWriteArrayList<String>()

            /** How account-service answers the IBAN lookup; answering nothing drops the connection. */
            @Volatile var accountAnswer: (HttpExchange) -> Unit = {}

            fun json(status: Int, body: String): (HttpExchange) -> Unit = { exchange ->
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
    }

    @Inject
    lateinit var settlement: SettlementAdapter

    private val debtor = UUID.randomUUID()

    @BeforeEach
    fun reset() {
        Stub.authorizations.clear()
        Stub.bookings.clear()
        Stub.accountLookups.clear()
    }

    /** EXTERNAL scope by default: a debit-only booking, so no account-service lookup is involved. */
    private fun payment(scope: DomesticTransferScope = DomesticTransferScope.EXTERNAL) = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "worker-thread-it",
        status = DomesticPaymentStatus.SENT_TO_CLEARING,
        debtorAccountId = debtor,
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Bob",
        amount = Money.of(BigDecimal("500.00"), "CZK"),
        variableSymbol = "12345",
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = "Worker thread IT",
        priority = DomesticPaymentPriority.STANDARD,
        transferScope = scope,
        technicalAccountCode = null,
        statementLabel = null,
        endToEndId = "DOM-WORKER-001",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private fun body(id: UUID, status: String = "COMPLETED", currency: String = "CZK", target: UUID? = null) =
        """{"id":"$id","status":"$status","type":"DEBIT","sourceAccountId":"$debtor","amount":500.00,""" +
            target?.let { """"targetAccountId":"$it",""" }.orEmpty() +
            """"currencyCode":"$currency","rail":"DOMESTIC","instructionType":"ONE_OFF","valueDate":"2026-01-20"}"""

    /** Runs [block] the way a Temporal activity does: a plain SDK-owned thread, then the activity wrapper. */
    private fun <T> onWorkerThread(block: suspend () -> T): T {
        val result = CompletableFuture<T>()
        Thread({
            try {
                check(Vertx.currentContext() == null) { "the worker thread must not carry a Vert.x context" }
                result.complete(runOnSafeVertxContext(block))
            } catch (e: Throwable) {
                result.completeExceptionally(e)
            }
        }, "temporal-activity-like-worker").start()
        return try {
            result.get(WORKER_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun settleFails(payment: DomesticPayment = payment()): Throwable =
        runCatching { onWorkerThread { settlement.settle(payment) } }.exceptionOrNull()
            ?: error("settle() unexpectedly succeeded")

    @Test
    fun `settlement on a Temporal-like worker thread carries the m2m bearer minted by the filter`() {
        val txId = UUID.randomUUID()
        Stub.status = 201
        Stub.body = body(txId)

        val outcome: SettlementOutcome = onWorkerThread { settlement.settle(payment()) }

        assertThat(outcome.settled).isTrue()
        assertThat(outcome.transactionId).isEqualTo(txId)
        assertThat(Stub.authorizations).containsExactly("Bearer ${Stub.M2M_TOKEN}")
        assertThat(Stub.accountLookups).describedAs("an external transfer asks nothing about the payee").isEmpty()
    }

    @Test
    fun `a real HTTP 409 is not a settlement and is not retried`() {
        Stub.status = 409
        Stub.body = """{"code":"CONCURRENT_UPDATE"}"""

        assertThat(settleFails()).isInstanceOf(SettlementUnavailableException::class.java)
            .hasMessageContaining("HTTP 409")
        assertThat(Stub.authorizations).hasSize(1)
    }

    @Test
    fun `a real 202 with a COMPLETED body is not settled`() {
        Stub.status = 202
        Stub.body = body(UUID.randomUUID())

        assertThat(settleFails()).isInstanceOf(SettlementUnavailableException::class.java)
            .hasMessageContaining("HTTP 202")
    }

    @Test
    fun `a real PENDING 201 is completion-uncertain, retried under the same key, and never settled`() {
        Stub.status = 201
        Stub.body = body(UUID.randomUUID(), status = "PENDING")

        val failure = settleFails()

        assertThat(failure).isInstanceOf(SettlementUnavailableException::class.java)
        assertThat(generateSequence(failure) { it.cause }.any { it is TransactionCompletionUncertainException })
            .isTrue()
        assertThat(Stub.authorizations).hasSize(3)
    }

    @Test
    fun `a real COMPLETED 201 for a different booking is not settled`() {
        Stub.status = 201
        Stub.body = body(UUID.randomUUID(), currency = "EUR")

        assertThat(settleFails()).isInstanceOf(SettlementUnavailableException::class.java)
            .hasMessageContaining("does not match")
    }

    /** account-service recovered: the SAME payment, as Temporal re-presents it, is booked once and two-sided. */
    private fun assertBookedOnceAfterRecovery(payment: DomesticPayment) {
        val payee = UUID.randomUUID()
        val txId = UUID.randomUUID()
        Stub.accountAnswer = Stub.json(200, """{"id":"$payee","partyId":"${UUID.randomUUID()}"}""")
        Stub.status = 201
        Stub.body = body(txId, target = payee)

        val outcome = onWorkerThread { settlement.settle(payment) }

        assertThat(outcome.transactionId).isEqualTo(txId)
        assertThat(Stub.bookings).hasSize(1)
        assertThat(Stub.bookings.single())
            .contains(""""targetAccountId":"$payee"""", """"idempotencyKey":"domestic-settlement-${payment.id}"""")
    }

    @Test
    fun `an in-house payment is not booked while account-service cannot answer, then once and two-sided`() {
        // The stub would accept a debit-only booking, so only the refusal to send one keeps this test green.
        Stub.status = 201
        Stub.body = body(UUID.randomUUID())
        val payment = payment(DomesticTransferScope.INTERNAL_CLIENT)
        val unavailable = listOf(401, 429, 500, 503).associate { "HTTP $it" to Stub.json(it, "{}") } + mapOf(
            "a 404 without a code" to Stub.json(404, """{"error":"Account not found"}"""),
            "a 404 with another code" to Stub.json(404, """{"code":"NOT_FOUND"}"""),
            "a 404 that is not JSON" to Stub.json(404, "<html>ACCOUNT_NOT_FOUND</html>"),
            "a 404 without a body" to { exchange: HttpExchange -> exchange.sendResponseHeaders(404, -1) },
            "an id that is not a UUID" to Stub.json(200, """{"id":"not-a-uuid","partyId":"${UUID.randomUUID()}"}"""),
            "a body without an id" to Stub.json(200, "{}"),
            "a dropped connection" to { _: HttpExchange -> },
        )

        unavailable.forEach { (answer, behaviour) ->
            Stub.accountAnswer = behaviour
            Stub.accountLookups.clear()

            assertThat(settleFails(payment)).describedAs(answer)
                .isInstanceOf(SettlementUnavailableException::class.java)
                .hasMessageContaining("did not resolve the payee")
            assertThat(Stub.accountLookups).describedAs(answer).isNotEmpty()
            assertThat(Stub.bookings).describedAs(answer).isEmpty()
        }

        assertBookedOnceAfterRecovery(payment)
    }

    /**
     * Guards the behaviour; it is not a regression test for #19345, because the eight-second limit already
     * stopped the old code before it could book. Takes all three in-process attempts, about 25 seconds.
     */
    @Test
    fun `an in-house payment is not booked when the payee lookup times out, then once and two-sided`() {
        Stub.status = 201
        Stub.body = body(UUID.randomUUID())
        val payment = payment(DomesticTransferScope.INTERNAL_CLIENT)
        val release = CountDownLatch(1)
        Stub.accountAnswer = { exchange ->
            release.await()
            Stub.json(503, "{}")(exchange)
        }

        try {
            assertThat(settleFails(payment)).isInstanceOf(SettlementUnavailableException::class.java)
            assertThat(Stub.bookings).isEmpty()
        } finally {
            release.countDown()
        }

        assertBookedOnceAfterRecovery(payment)
    }

    @Test
    fun `an in-house payment whose payee account does not exist is refused, not booked debit-only`() {
        Stub.status = 201
        Stub.body = body(UUID.randomUUID())
        Stub.accountAnswer = Stub.json(
            404,
            """{"traceId":"t","status":404,"code":"ACCOUNT_NOT_FOUND","message":"No account","details":[]}""",
        )

        assertThat(settleFails(payment(DomesticTransferScope.INTERNAL_CLIENT)))
            .isInstanceOf(SettlementUnavailableException::class.java)
            .hasMessageContaining("does not exist")
        assertThat(Stub.accountLookups).hasSize(1)
        assertThat(Stub.bookings).isEmpty()
    }

    private companion object {
        const val WORKER_WAIT_SECONDS = 60L
    }
}
