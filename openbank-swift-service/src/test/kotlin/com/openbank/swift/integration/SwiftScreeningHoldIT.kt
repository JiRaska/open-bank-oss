// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.port.out.SwiftScreeningCasePort
import com.openbank.swift.application.port.out.SwiftScreeningHoldQuery
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/** #15724: the SQL behind a screening hold, against PostgreSQL and the V17 table. */
@QuarkusTest
@QuarkusTestResource(SwiftOperatorTransitionOutboxIT.InMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.swift.it.PostgresRedisTestResource::class)
@TestSecurity(user = "screening-hold-test", roles = ["ROLE_PAYMENTS"])
class SwiftScreeningHoldIT {
    @Inject
    lateinit var cases: SwiftScreeningCasePort

    @Inject
    lateinit var holds: SwiftScreeningHoldQuery

    @Inject
    lateinit var messages: SwiftRepository

    @Inject
    lateinit var dataSource: DataSource

    private val now = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @AfterEach
    fun removeCases() {
        dataSource.connection.use { c ->
            c.createStatement().use { it.executeUpdate("delete from swift_screening_cases") }
        }
    }

    @Test
    fun `a hold leaves the retry schedule and asks for its case once, in the same transaction`() {
        val id = send()
        update("update swift_messages set debtor_standing_next_at = now() where id = ?", id)
        val first = record(hold(id))
        assertThat(record(hold(id)).id).isEqualTo(first.id)
        assertThat(count("$MESSAGE and debtor_standing_next_at is null", id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isEqualTo(1)
        assertThat(onContext { cases.findHold(id, 1) }).isEqualTo(first)
        assertThat(first).isEqualTo(hold(id).copy(id = first.id, review = 1, heldEvent = first.heldEvent))
        assertThat(onContext { cases.findHold(id, 2) }).isNull()

        val second = record(hold(id).copy(findings = setOf("c3")))
        assertThat(second.review).isEqualTo(2)
        assertThat(count(EVENT, id)).isEqualTo(2)
        assertThat(count("$EVENT and payload::text like '%payment-hold:swift:$id:2%'", id)).isEqualTo(1)
    }

    @Test
    fun `a hold is asked for again until its case is open, and then forgets the event`() {
        val id = send()
        val held = record(hold(id))
        assertThat(onContext { holds.oldestUnopenedSince() }).isEqualTo(now)
        assertThat(onContext { cases.dueUnopened(now.plusSeconds(HOLD_WAIT_SECONDS - 1), BATCH) }).isEmpty()
        val due = now.plusSeconds(HOLD_WAIT_SECONDS)
        assertThat(onContext { cases.dueUnopened(due, BATCH) }).containsExactly(held)

        onContext { cases.postpone(held.id, due.plusSeconds(1), again(held)) }
        assertThat(count(EVENT, id)).isEqualTo(2)
        assertThat(onContext { cases.dueUnopened(due, BATCH) }).isEmpty()
        assertThat(onContext { cases.dueUnopened(due.plusSeconds(1), BATCH) }.single().caseAttempts).isEqualTo(1)

        onContext { cases.markOpened(held.id, due) }
        assertThat(count("$CASE and held_event is null", held.id)).isEqualTo(1)
        assertThat(onContext { holds.oldestUnopenedSince() }).isNull()
        assertThat(onContext { holds.oldestHeldSince() }).isEqualTo(now)
        // Another replica that read the row before is late: nothing is sent.
        onContext { cases.postpone(held.id, due.plusSeconds(2), again(held)) }
        assertThat(count(EVENT, id)).isEqualTo(2)
    }

    @Test
    fun `a held message cannot be acknowledged out of its hold`() {
        val id = send()
        val held = record(hold(id))
        given().contentType("application/json").body("""{"ackRef":"ACK"}""")
            .post("/api/v1/swift/$id/ack").then().statusCode(409)
        assertThat(count("$MESSAGE and status = 'VALIDATED'", id)).isEqualTo(1)
        assertThat(onContext { cases.decide(held.id, ScreeningDecisionOutcome.CLEARED, now) }).isTrue()
        assertThat(count("$MESSAGE and debtor_standing_next_at is not null", id)).isEqualTo(1)
    }

    @Test
    fun `a decided hold is not asked for again`() {
        val held = record(hold(send()))
        onContext { cases.decide(held.id, ScreeningDecisionOutcome.BLOCKED, now) }
        assertThat(onContext { cases.dueUnopened(now.plusSeconds(HOLD_WAIT_SECONDS), BATCH) }).isEmpty()
        assertThat(onContext { holds.oldestUnopenedSince() }).isNull()
    }

    @Test
    fun `a hold whose event cannot be written is not stored`() {
        val id = send()
        assertThatThrownBy { onContext { cases.record(hold(id)) { error("no event") } } }
        assertThat(onContext { cases.findHold(id, 1) }).isNull()
    }

    @Test
    fun `the case of a rejection is retried and keeps its text only until it is open`() {
        val id = send()
        val rejected = record(hold(id).copy(verdict = ScreeningCaseVerdict.REJECT, alertDetail = "one finding"))
        assertThat(rejected.review).isNull()
        assertThat(count(EVENT, id)).isZero()
        val later = now.plusSeconds(LATER_SECONDS)
        assertThat(onContext { cases.dueUnopened(now, BATCH) }).isEmpty()
        assertThat(onContext { cases.dueUnopened(later, BATCH) }).containsExactly(rejected)
        assertThat(onContext { holds.oldestUnopenedSince() }).isEqualTo(now)

        onContext { cases.postpone(rejected.id, later.plusSeconds(1)) }
        assertThat(onContext { cases.dueUnopened(later, BATCH) }).isEmpty()
        assertThat(onContext { cases.dueUnopened(later.plusSeconds(1), BATCH) }.single().caseAttempts).isEqualTo(1)

        onContext { cases.markOpened(rejected.id, later) }
        assertThat(onContext { holds.oldestUnopenedSince() }).isNull()
        assertThat(count("$CASE and alert_detail is null and matched_entity is null", rejected.id)).isEqualTo(1)
    }

    @Test
    fun `the message keeps who created it`() {
        assertThat(count("$MESSAGE and created_by = 'screening-hold-test'", send())).isEqualTo(1)
    }

    @Test
    fun `CLEARED schedules the message again and restarts its window, once`() {
        val id = send()
        val held = record(hold(id))
        assertThat(onContext { holds.oldestHeldSince() }).isEqualTo(now)
        assertThat(onContext { cases.clearedFindings(id, ALERT) }).isEmpty()

        assertThat(onContext { cases.decide(held.id, ScreeningDecisionOutcome.CLEARED, now) }).isTrue()
        assertThat(onContext { cases.clearedFindings(id, ALERT) }).isEqualTo(FINDINGS)
        assertThat(count("$MESSAGE and debtor_standing_next_at = release_window_started_at", id)).isEqualTo(1)
        assertThat(onContext { messages.findById(id) }?.releaseWindowStartedAt).isEqualTo(now)
        assertThat(onContext { holds.oldestHeldSince() }).isNull()

        assertThat(onContext { cases.decide(held.id, ScreeningDecisionOutcome.BLOCKED, now) }).isFalse()
        assertThat(onContext { cases.findHold(id, 1) }?.decision).isEqualTo(ScreeningDecisionOutcome.CLEARED)
    }

    @Test
    fun `a later hold with other findings replaces an earlier clearance`() {
        val id = send()
        val first = record(hold(id))
        onContext { cases.decide(first.id, ScreeningDecisionOutcome.CLEARED, now) }
        val later = hold(id).copy(findings = setOf("a1"), createdAt = now.plusSeconds(1))
        record(later)
        assertThat(onContext { cases.clearedFindings(id, ALERT) }).isEmpty()
        onContext { cases.decide(later.id, ScreeningDecisionOutcome.CLEARED, now) }
        assertThat(onContext { cases.clearedFindings(id, ALERT) }).containsExactly("a1")
        assertThat(onContext { cases.clearedFindings(id, "OTHER") }).isEmpty()
    }

    @Test
    fun `a sanctions hit without findings is reported as not clearable while it is the latest hold`() {
        val id = send()
        record(hold(id))
        record(hold(id).copy(alertCode = "SCREENING_UNAVAILABLE", findings = emptySet()))
        assertThat(onContext { holds.oldestNotClearableSince() }).isNull()

        val at = now.plusSeconds(1)
        record(hold(id).copy(findings = emptySet(), createdAt = at))
        assertThat(onContext { holds.oldestNotClearableSince() }).isEqualTo(at)
        record(hold(id).copy(findings = setOf("c3"), createdAt = now.plusSeconds(2)))
        assertThat(onContext { holds.oldestNotClearableSince() }).isNull()
    }

    @Test
    fun `clearing the case of a message that was already decided schedules nothing`() {
        val id = send()
        val held = record(hold(id))
        given().contentType("application/json").body("""{"reason":"operator"}""")
            .post("/api/v1/swift/$id/reject").then().statusCode(200)
        assertThat(onContext { holds.oldestHeldSince() }).isNull()
        // Compliance still gets its case, but nothing waits unsent any more.
        assertThat(onContext { holds.oldestUnopenedSince() }).isNull()
        assertThat(onContext { cases.dueUnopened(now.plusSeconds(HOLD_WAIT_SECONDS), BATCH) }).containsExactly(held)
        assertThat(onContext { cases.decide(held.id, ScreeningDecisionOutcome.CLEARED, now) }).isTrue()
        assertThat(count("$MESSAGE and debtor_standing_next_at is null and release_window_started_at is null", id))
            .isEqualTo(1)
    }

    /** VALIDATED, no claim, no retry time and no recorded hold. */
    @Test
    fun `a VALIDATED message that screening never held is not counted`() {
        val id = send()
        update("update swift_messages set created_at = '2019-01-01T00:00:00Z' where id = ?", id)
        assertThat(count("$MESSAGE and status = 'VALIDATED' and debtor_standing_next_at is null", id)).isEqualTo(1)
        assertThat(onContext { holds.oldestHeldSince() }).isNull()
    }

    private fun record(case: ScreeningCase): ScreeningCase = onContext {
        cases.record(case) { heldEvent(it.messageId, """{"caseKey":"${it.caseKey}"}""") }
    }

    private fun again(held: ScreeningCase) = heldEvent(held.messageId, checkNotNull(held.heldEvent))

    private fun heldEvent(messageId: UUID, payload: String) =
        SwiftOutboxMessage(aggregateId = messageId, eventType = "swift.payment.held", payload = payload)

    private fun hold(messageId: UUID) = ScreeningCase(
        id = UUID.randomUUID(),
        messageId = messageId,
        verdict = ScreeningCaseVerdict.HOLD,
        alertCode = ALERT,
        riskLevel = AmlCaseSeverity.HIGH,
        alertDetail = null,
        matchedEntity = null,
        findings = FINDINGS,
        createdAt = now,
    )

    /** Scheme submission is off in this profile, so the message stays VALIDATED. */
    private fun send(): UUID = UUID.fromString(
        given().contentType("application/json").body(
            """
            {"idempotencyKey":"${UUID.randomUUID()}","messageType":"MT103","senderBic":"SNDRBIC1",
             "receiverBic":"RCVRBIC1","transactionReference":"SCR-HOLD","valueDate":"20261103",
             "currency":"EUR","amountMinorUnits":100000,"orderingCustomerAccount":"CZ6508000000192000145399",
             "orderingCustomerName":"Ordering Customer","orderingCustomerAccountId":"${UUID.randomUUID()}",
             "beneficiaryAccount":"DE89370400440532013000","beneficiaryName":"Beneficiary",
             "chargeCode":"SHA","priority":"NORMAL"}
            """.trimIndent(),
        ).post("/api/v1/swift").then().statusCode(201).extract().path<String>("id"),
    )

    private fun <T> onContext(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun update(sql: String, id: UUID) {
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use {
                it.setObject(1, id)
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun count(sql: String, id: UUID): Int = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { r ->
                check(r.next())
                r.getInt(1)
            }
        }
    }

    private companion object {
        const val CASE = "select count(*) from swift_screening_cases where id = ?"
        const val EVENT =
            "select count(*) from swift_outbox where aggregate_id = ? and event_type = 'swift.payment.held'"
        const val MESSAGE = "select count(*) from swift_messages where id = ?"
        const val LATER_SECONDS = 61L
        const val HOLD_WAIT_SECONDS = 300L
        const val BATCH = 10
        const val ALERT = "SANCTIONS_HIT"
        val FINDINGS = setOf("a1", "b2")
    }
}
