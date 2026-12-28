// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.application.port.out.SchemeGatewayPort
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeMessageCheckFailedException
import com.openbank.swift.application.port.out.SchemeSubmissionOutcome
import com.openbank.swift.application.port.out.SettlementOutcome
import com.openbank.swift.application.port.out.SettlementPort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.port.out.SwiftSchemeDispatchQuery
import com.openbank.swift.application.usecase.SwiftDebtorStanding
import com.openbank.swift.application.usecase.SwiftSchemeDispatch
import com.openbank.swift.application.usecase.SwiftService
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #15724 over real HTTP, PostgreSQL and the REAL scheduler: only the scheme, the ledger and
 * account-service are replaced. Every assertion about "not sent" reads the scheme's own call count.
 */
@QuarkusTest
@TestProfile(SwiftDebtorStandingRetryIT.Profile::class)
@QuarkusTestResource(SwiftOperatorTransitionOutboxIT.InMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.swift.it.PostgresRedisTestResource::class)
@TestSecurity(user = "standing-test", roles = ["ROLE_PAYMENTS"])
class SwiftDebtorStandingRetryIT {
    open class Profile : QuarkusTestProfile {
        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(CountingScheme::class.java, Ledger::class.java)
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.swift.scheme-submission.enabled" to "true",
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.swift.debtor-standing-retry.enabled" to "true",
            "openbank.swift.debtor-standing-retry.every" to "1s",
            "openbank.swift.debtor-standing-retry.delayed" to "1s",
            "openbank.swift.debtor-standing-retry.backoff-base" to "PT0.5S",
            "openbank.swift.debtor-standing-retry.backoff-max" to "PT0.5S",
            "openbank.swift.debtor-standing-retry.max-retries" to "2",
        )
    }

    @Alternative
    @ApplicationScoped
    class CountingScheme : SchemeGatewayPort {
        override suspend fun submit(message: SwiftMessage): SchemeSubmissionOutcome {
            submissions.computeIfAbsent(message.id) { AtomicInteger() }.incrementAndGet()
            message.orderingCustomerAccountId?.let { schemeFailures[it] }?.invoke()
            return SchemeSubmissionOutcome(true, null, "<pacs.008/>")
        }
    }

    @Alternative
    @ApplicationScoped
    class Ledger : SettlementPort {
        override suspend fun settle(message: SwiftMessage) = SettlementOutcome(true, UUID.randomUUID())
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var repository: SwiftRepository

    @Inject
    lateinit var dispatch: SwiftSchemeDispatch

    @Inject
    lateinit var swift: SwiftService

    @Inject
    lateinit var held: SwiftSchemeDispatchQuery

    @AfterEach
    fun reset() {
        StubAccountStandingPort.answers.clear()
        schemeFailures.clear()
    }

    @Test
    fun `an account that may not be debited rejects the message unsent, with a neutral reason and one event`() {
        val account = accountAnswering { DebtorStanding.REFUSED }
        val body = send(account)
        val id = UUID.fromString(body["id"] as String)

        assertThat(body["status"]).isEqualTo("REJECTED")
        assertThat(body["rejectionReason"]).isEqualTo(SwiftDebtorStanding.REJECTION_REASON)
        assertThat(sentToScheme(id)).isZero()
        assertThat(count("$ROW and status = 'REJECTED' and booking_first_due_at is null", id)).isEqualTo(1)
        assertThat(count("$EVENT and payload::jsonb->>'status' = 'REJECTED'", id)).isEqualTo(1)
        assertThat(
            count(
                "select count(*) from swift_messages m join swift_outbox o on o.aggregate_id = m.id " +
                    "where m.id = ? and m.xmin = o.xmin",
                id,
            ),
        ).describedAs("rejection and its event commit together").isEqualTo(1)
    }

    @Test
    fun `no answer holds the message, and the cron sends it once when the answer is yes`() {
        val asked = AtomicInteger()
        val account = accountAnswering {
            if (asked.incrementAndGet() == 1) DebtorStanding.UNAVAILABLE else DebtorStanding.ALLOWED
        }
        val body = send(account)
        val id = UUID.fromString(body["id"] as String)
        assertThat(body["status"]).isEqualTo("VALIDATED")

        await(id, "COMPLETED")
        Thread.sleep(SETTLE_MS)
        assertThat(sentToScheme(id)).isEqualTo(1)
        assertThat(count("$ROW and debtor_standing_next_at is null", id)).isEqualTo(1)
    }

    @Test
    fun `an account frozen after validation is rejected by the retry, unsent`() {
        val asked = AtomicInteger()
        val account = accountAnswering {
            if (asked.incrementAndGet() == 1) DebtorStanding.UNAVAILABLE else DebtorStanding.REFUSED
        }
        val id = UUID.fromString(send(account)["id"] as String)
        await(id, "REJECTED")
        assertThat(sentToScheme(id)).isZero()
    }

    @Test
    fun `with no answer at all the message ends REJECTED unsent after the bounded retries`() {
        val asked = AtomicInteger()
        val account = accountAnswering {
            asked.incrementAndGet()
            DebtorStanding.UNAVAILABLE
        }
        val id = UUID.fromString(send(account)["id"] as String)
        await(id, "REJECTED")
        Thread.sleep(SETTLE_MS)
        // The first check and two retries.
        assertThat(asked.get()).isEqualTo(3)
        assertThat(sentToScheme(id)).isZero()
        assertThat(count("$ROW and rejection_reason = '${SwiftDebtorStanding.NO_ANSWER_REASON}'", id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isEqualTo(1)
    }

    /** A VALIDATED row written before V15 has a NULL schedule. No sweep may touch it. */
    @Test
    fun `a VALIDATED message that was never scheduled is left exactly as it is`() {
        val account = accountAnswering { DebtorStanding.UNAVAILABLE }
        val old = copyAsUnscheduled(UUID.fromString(send(account)["id"] as String))
        val before = rowVersion(old)
        StubAccountStandingPort.answers[account] = { DebtorStanding.ALLOWED }

        // Control: a scheduled message is processed meanwhile, so the sweep really ran.
        val asked = AtomicInteger()
        val live = send(
            accountAnswering {
                if (asked.incrementAndGet() == 1) DebtorStanding.UNAVAILABLE else DebtorStanding.ALLOWED
            },
        )
        await(UUID.fromString(live["id"] as String), "COMPLETED")
        Thread.sleep(SETTLE_MS)

        assertThat(rowVersion(old)).isEqualTo(before)
        assertThat(sentToScheme(old)).isZero()
    }

    @Test
    fun `a message already claimed for the scheme is neither re-sent, retried nor rejected`() {
        val account = accountAnswering { DebtorStanding.UNAVAILABLE }
        val id = UUID.fromString(send(account)["id"] as String)
        update(
            "update swift_messages set scheme_dispatched_at = now(), debtor_standing_next_at = now() where id = ?",
            id,
        )
        val before = rowVersion(id)
        StubAccountStandingPort.answers[account] = { DebtorStanding.REFUSED }
        Thread.sleep(SETTLE_MS)

        val claimed = onContext { checkNotNull(repository.findById(id)) }
        assertThat(onContext { dispatch.dispatch(claimed) }.status).isEqualTo(SwiftStatus.VALIDATED)
        // A caller holding a copy read before the claim must not reject the claimed row either.
        val stale = claimed.copy(schemeDispatchedAt = null)
        assertThat(onContext { dispatch.dispatch(stale) }.status).isEqualTo(SwiftStatus.VALIDATED)

        assertThat(rowVersion(id)).isEqualTo(before)
        assertThat(count(EVENT, id)).isZero()
        assertThat(sentToScheme(id)).isZero()
    }

    @Test
    fun `the scheme claim takes the message off the retry schedule`() {
        val account = accountAnswering { DebtorStanding.UNAVAILABLE }
        val id = UUID.fromString(send(account)["id"] as String)
        update("update swift_messages set debtor_standing_next_at = now() + interval '1 hour' where id = ?", id)
        assertThat(onContext { repository.claimSchemeDispatch(id, Instant.now()) }).isTrue()
        assertThat(count("$ROW and debtor_standing_next_at is null", id)).isEqualTo(1)
    }

    @Test
    fun `a refused scheme connection reopens the message and the sweep submits it again`() {
        val account = accountAnswering { DebtorStanding.ALLOWED }
        schemeFailures[account] = { refuse(leftThisProcess = false) }
        val id = UUID.fromString(send(account)["id"] as String)
        assertThat(stranded(id)).isZero()

        schemeFailures.remove(account)
        await(id, "COMPLETED")
        assertThat(count("$ROW and scheme_dispatched_at is not null", id)).isEqualTo(1)
    }

    @Test
    fun `a scheme that stays unreachable ends in one rejection with the technical reason`() {
        val account = accountAnswering { DebtorStanding.ALLOWED }
        schemeFailures[account] = { refuse(leftThisProcess = false) }
        val id = UUID.fromString(send(account)["id"] as String)
        await(id, "REJECTED")
        assertThat(count("$ROW and rejection_reason = 'TECHNICAL_ERROR' and scheme_dispatched_at is null", id))
            .isEqualTo(1)
        assertThat(count(EVENT, id)).isEqualTo(1)
        // The first submission and the two retries of this profile.
        assertThat(sentToScheme(id)).isEqualTo(3)
        assertThat(stranded(id)).isZero()
    }

    @Test
    fun `a message that cannot be checked outlives the retries and is sent once the fault is gone`() {
        val account = accountAnswering { DebtorStanding.ALLOWED }
        schemeFailures[account] = { throw SchemeMessageCheckFailedException(account, IllegalStateException("fault")) }
        val id = UUID.fromString(send(account)["id"] as String)
        Thread.sleep(SETTLE_MS)
        assertThat(count("$ROW and status = 'VALIDATED' and scheme_dispatched_at is null", id)).isEqualTo(1)
        assertThat(stranded(id)).isZero()

        schemeFailures.remove(account)
        await(id, "COMPLETED")
    }

    @Test
    fun `a scheme failure that may have sent the message keeps the claim and is not retried`() {
        val account = accountAnswering { DebtorStanding.ALLOWED }
        schemeFailures[account] = { refuse(leftThisProcess = true) }
        val id = UUID.fromString(send(account)["id"] as String)
        schemeFailures.remove(account)
        Thread.sleep(SETTLE_MS)
        assertThat(count("$ROW and status = 'VALIDATED' and scheme_dispatched_at is not null", id)).isEqualTo(1)
        assertThat(sentToScheme(id)).isEqualTo(1)
    }

    /** The release breaks off after the message was stored, as in a crash before any answer. */
    @Test
    fun `a message whose release broke off is picked up by the sweep and sent once`() {
        val account = accountAnswering { error("process died") }
        val key = UUID.randomUUID()
        val answer = given().contentType("application/json").body(payload(key, account)).post("/api/v1/swift")
        assertThat(answer.statusCode).isGreaterThanOrEqualTo(400)
        val id = onContext { checkNotNull(repository.findByIdempotencyKey(key.toString())) }.id
        assertThat(count("$ROW and status = 'VALIDATED' and debtor_standing_next_at > now()", id)).isEqualTo(1)

        StubAccountStandingPort.answers[account] = { DebtorStanding.ALLOWED }
        update("update swift_messages set debtor_standing_next_at = now() where id = ?", id)
        await(id, "COMPLETED")
        assertThat(sentToScheme(id)).isEqualTo(1)
    }

    @Test
    fun `an operator who read the message before it was claimed can neither reject nor acknowledge it`() {
        val sent = send(accountAnswering { DebtorStanding.UNAVAILABLE })
        val id = copyAsUnscheduled(UUID.fromString(sent["id"] as String))
        val seen = onContext { checkNotNull(repository.findById(id)) }
        assertThat(onContext { repository.claimSchemeDispatch(id, Instant.now()) }).isTrue()
        val before = rowVersion(id)

        listOf(SwiftStatus.REJECTED, SwiftStatus.ACKNOWLEDGED).forEach { assertDecisionRefused(seen, it) }
        given().contentType("application/json").body("""{"reason":"operator"}""")
            .post("/api/v1/swift/$id/reject").then().statusCode(409)

        assertThat(rowVersion(id)).isEqualTo(before)
        assertThat(count(EVENT, id)).isZero()
    }

    @Test
    fun `an operator who read the message before it was sent cannot overwrite the result`() {
        val id = UUID.fromString(send(accountAnswering { DebtorStanding.ALLOWED })["id"] as String)
        await(id, "COMPLETED")
        val before = rowVersion(id)
        val seen = onContext { checkNotNull(repository.findById(id)) }
            .copy(status = SwiftStatus.VALIDATED, schemeDispatchedAt = null)
        assertDecisionRefused(seen, SwiftStatus.REJECTED)
        assertThat(rowVersion(id)).isEqualTo(before)
    }

    @Test
    fun `only a VALIDATED message with an open claim counts as held`() {
        val sent = send(accountAnswering { DebtorStanding.UNAVAILABLE })
        val id = copyAsUnscheduled(UUID.fromString(sent["id"] as String))
        val claimedAt = Instant.parse("2020-01-01T00:00:00Z")
        update("update swift_messages set created_at = '2019-01-01T00:00:00Z' where id = ?", id)
        assertThat(onContext { held.oldestHeldAt() }).isNotEqualTo(claimedAt)

        assertThat(onContext { repository.claimSchemeDispatch(id, claimedAt) }).isTrue()
        assertThat(onContext { held.oldestHeldAt() }).isEqualTo(claimedAt)

        update("update swift_messages set status = 'SENT' where id = ?", id)
        assertThat(onContext { held.oldestHeldAt() }).isNotEqualTo(claimedAt)
    }

    /** The two manual ways out in the operations page, statement by statement. */
    @Test
    fun `a held message that was sent is booked once, and one that was not is rejected by the sweep`() {
        val source = UUID.fromString(send(accountAnswering { DebtorStanding.UNAVAILABLE })["id"] as String)
        val claimedAt = Instant.now().minusSeconds(3_600)
        // As in the operations page: a held message is always older than the retry deadline.
        update("update swift_messages set created_at = now() - interval '2 hours' where id = ?", source)
        val accepted = copyAsUnscheduled(source)
        val neverReceived = copyAsUnscheduled(source)
        listOf(accepted, neverReceived).forEach { id ->
            assertThat(onContext { repository.claimSchemeDispatch(id, claimedAt) }).isTrue()
        }

        update(
            "update swift_messages set status = 'SENT', booking_first_due_at = scheme_dispatched_at, " +
                "booking_clock_covered = true, updated_at = now(), version = version + 1 where id = ? " +
                "and status = 'VALIDATED' and scheme_dispatched_at < now() - interval '15 minutes'",
            accepted,
        )
        val message = onContext { checkNotNull(repository.findById(accepted)) }
        assertThat(onContext { swift.settleAccepted(message) }.message.status).isEqualTo(SwiftStatus.COMPLETED)
        assertThat(sentToScheme(accepted)).isZero()

        update(
            "update swift_messages set scheme_dispatched_at = null, debtor_standing_next_at = now() where id = ? " +
                "and status = 'VALIDATED' and scheme_dispatched_at < now() - interval '15 minutes'",
            neverReceived,
        )
        await(neverReceived, "REJECTED")
        assertThat(count(EVENT, neverReceived)).isEqualTo(1)
        assertThat(sentToScheme(neverReceived)).isZero()
    }

    @Test
    fun `an operator can still reject a waiting message, and it can then no longer be claimed`() {
        val sent = send(accountAnswering { DebtorStanding.UNAVAILABLE })
        val id = copyAsUnscheduled(UUID.fromString(sent["id"] as String))
        given().contentType("application/json").body("""{"reason":"operator"}""")
            .post("/api/v1/swift/$id/reject").then().statusCode(200)
        assertThat(onContext { repository.claimSchemeDispatch(id, Instant.now()) }).isFalse()
        assertThat(count("$ROW and status = 'REJECTED'", id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isEqualTo(1)
    }

    @Test
    fun `an MT103 without an ordering account id is a 400 and stores nothing`() {
        val key = UUID.randomUUID()
        given().contentType("application/json").body(payload(key, null)).post("/api/v1/swift").then().statusCode(400)
        val stored = dataSource.connection.use { c ->
            c.prepareStatement("select count(*) from swift_messages where idempotency_key = ?").use { s ->
                s.setString(1, key.toString())
                s.executeQuery().use { r ->
                    check(r.next())
                    r.getInt(1)
                }
            }
        }
        assertThat(stored).isZero()
    }

    private fun refuse(leftThisProcess: Boolean): Nothing =
        throw SchemeGatewayUnavailableException(RuntimeException("no answer"), leftThisProcess)

    /** VALIDATED with neither a claim nor a retry time: nothing would move the message any more. */
    private fun stranded(id: UUID): Int = count(
        "$ROW and status = 'VALIDATED' and scheme_dispatched_at is null and debtor_standing_next_at is null",
        id,
    )

    private fun assertDecisionRefused(seen: SwiftMessage, decision: SwiftStatus) {
        val event = OutboxMessage(aggregateId = seen.id, eventType = "swift.message.status-changed", payload = "{}")
        assertThatThrownBy {
            onContext { repository.decideByOperator(seen.copy(status = decision), seen.status, event) }
        }.hasStackTraceContaining("ResourceConflictException")
    }

    private fun accountAnswering(answer: () -> DebtorStanding): UUID =
        UUID.randomUUID().also { StubAccountStandingPort.answers[it] = answer }

    private fun send(account: UUID): Map<String, Any?> =
        given().contentType("application/json").body(payload(UUID.randomUUID(), account)).post("/api/v1/swift")
            .then().statusCode(201).extract().jsonPath().getMap("")

    private fun today(): String = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)

    private fun payload(key: UUID, account: UUID?) = """
        {"idempotencyKey":"$key","messageType":"MT103","senderBic":"OPBKCZPP",
        "receiverBic":"DEUTDEFF","transactionReference":"DS-${key.toString().take(10)}",
        "valueDate":"${today()}","currency":"EUR","amountMinorUnits":125000,
        "orderingCustomerAccount":"DE89370400440532013000",
        "orderingCustomerAccountId":${account?.let { "\"$it\"" }},
        "orderingCustomerName":"Alice","beneficiaryAccount":"GB33BUKB20201555555555",
        "beneficiaryName":"Bob","chargeCode":"SHA","priority":"NORMAL"}
    """.trimIndent()

    private fun await(id: UUID, status: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (count("$ROW and status = '$status'", id) == 0 && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
        assertThat(count("$ROW and status = '$status'", id)).describedAs("message reached %s", status).isEqualTo(1)
    }

    private fun sentToScheme(id: UUID): Int = submissions[id]?.get() ?: 0

    private fun <T> onContext(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun update(sql: String, id: UUID) = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            assertThat(s.executeUpdate()).isEqualTo(1)
        }
    }

    /** A new VALIDATED row with the V15 columns at their defaults, as the migration leaves existing rows. */
    private fun copyAsUnscheduled(source: UUID): UUID {
        val id = UUID.randomUUID()
        update(
            """
            insert into swift_messages
            select (jsonb_populate_record(null::swift_messages, to_jsonb(m) || jsonb_build_object(
                'id', '$id', 'idempotency_key', '$id', 'status', 'VALIDATED', 'rejection_reason', null,
                'debtor_standing_next_at', null, 'debtor_standing_attempts', 0))).*
            from swift_messages m where m.id = ?
            """.trimIndent(),
            source,
        )
        return id
    }

    /** `xmin` changes with any UPDATE of the row, whatever column it writes. */
    private fun rowVersion(id: UUID): Int = count("select xmin::text::bigint from swift_messages where id = ?", id)

    private fun count(sql: String, id: UUID): Int = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { r ->
                check(r.next())
                r.getInt(1)
            }
        }
    }

    companion object {
        private const val WAIT_SECONDS = 30L
        private const val POLL_MS = 200L
        private const val SETTLE_MS = 3_000L
        private const val ROW = "select count(*) from swift_messages where id = ?"
        private const val EVENT = "select count(*) from swift_outbox where aggregate_id = ?"

        val submissions = ConcurrentHashMap<UUID, AtomicInteger>()

        /** Per ordering account: throws in place of the scheme's answer. */
        val schemeFailures = ConcurrentHashMap<UUID, () -> Unit>()
    }
}
