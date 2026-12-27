// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.libs.governance.StaffIdentity
import com.openbank.swift.application.port.out.AccountDebit
import com.openbank.swift.application.port.out.AccountDebitPort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.usecase.DecideDispatchResolution
import com.openbank.swift.application.usecase.ProposeDispatchResolution
import com.openbank.swift.application.usecase.SwiftDispatchResolutionService
import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.DispatchResolutionStatus
import com.openbank.swift.domain.model.SchemeAnswer
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.domain.model.UnrelatedDebit
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import io.smallrye.mutiny.coroutines.uni
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.SQLException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/** #15724: the resolution of a held MT103 over HTTP and against PostgreSQL. Only the debit search is replaced. */
@QuarkusTest
@QuarkusTestResource(SwiftOperatorTransitionOutboxIT.InMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.swift.it.PostgresRedisTestResource::class)
@TestSecurity(user = "anna", roles = ["ROLE_PAYMENTS", "ROLE_OPERATOR"])
@OidcSecurity(claims = [Claim(key = "person_id", value = "person-anna"), Claim(key = "amr", value = "otp")])
class SwiftDispatchResolutionIT {
    @Alternative
    @Priority(1)
    @ApplicationScoped
    class StubDebits : AccountDebitPort {
        override suspend fun debitsSince(accountId: UUID, since: Instant): List<AccountDebit> =
            debits[accountId].orEmpty()
    }

    @Inject
    lateinit var service: SwiftDispatchResolutionService

    @Inject
    lateinit var messages: SwiftRepository

    @Inject
    lateinit var dataSource: DataSource

    private val claimedAt = Instant.now().minusSeconds(CLAIM_AGE_SECONDS).truncatedTo(ChronoUnit.MICROS)

    @Test
    fun `HTTP - one person records the answer, cannot decide it, and the message stays held`() {
        val id = held()
        val key = UUID.randomUUID().toString()
        val first = post(id, key).statusCode(201).body("status", equalTo("PROPOSED"))
            .body("proposedBy", equalTo("anna")).extract().path<String>("id")
        post(id, key).statusCode(201).body("id", equalTo(first))
        post(id, UUID.randomUUID().toString()).statusCode(409)
        given().contentType("application/json").body("""{"answer":"SENT","evidenceReference":"report 7"}""")
            .post("/api/v1/swift/$id/dispatch-resolutions").then().statusCode(400)

        given().contentType("application/json").body("""{"approve":true,"note":"checked","noManualBooking":true}""")
            .patch("/api/v1/swift/$id/dispatch-resolutions/$first").then().statusCode(403)
        given().get("/api/v1/swift/$id/dispatch-resolutions").then().statusCode(200).body("$", hasSize<Any>(1))
        assertThat(count("$MESSAGE and status = 'VALIDATED' and scheme_dispatched_at is not null", id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isZero()
    }

    @Test
    @TestSecurity(user = "anna-admin", roles = ["ROLE_PAYMENTS", "ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "person_id", value = "person-anna"), Claim(key = "amr", value = "otp")])
    fun `HTTP - another account of the same person cannot decide`() {
        val id = held()
        val resolution = propose(id, SchemeAnswer.NOT_SENT)
        given().contentType("application/json").body("""{"approve":true,"note":"checked","noManualBooking":true}""")
            .patch("/api/v1/swift/$id/dispatch-resolutions/${resolution.id}").then().statusCode(403)
        assertThat(count(UNTOUCHED, id)).isEqualTo(1)
        assertThat(count("$MESSAGE and created_by_person = 'person-anna'", id)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "anna", roles = ["ROLE_PAYMENTS", "ROLE_OPERATOR"])
    @OidcSecurity(claims = [Claim(key = "amr", value = "otp")])
    fun `HTTP - an account without a person id records nothing`() {
        post(held(), UUID.randomUUID().toString()).statusCode(409)
    }

    @Test
    @TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
    fun `HTTP - a viewer reads the history and proposes nothing`() {
        val id = UUID.randomUUID()
        post(id, "key").statusCode(403)
        given().get("/api/v1/swift/$id/dispatch-resolutions").then().statusCode(404)
    }

    @Test
    fun `SENT opens the booking clock and publishes one event`() {
        val id = held()
        val resolution = propose(id, SchemeAnswer.SENT)
        decide(resolution)
        decide(resolution)
        assertThat(
            count(
                "$MESSAGE and status = 'SENT' and booking_first_due_at = scheme_dispatched_at " +
                    "and booking_clock_covered and booking_proven_at is null and booking_redrive_stopped_at is null",
                id,
            ),
        ).isEqualTo(1)
        assertThat(count(EVENT, id)).isEqualTo(1)
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class, names = ["SENT", "NOT_SENT"])
    fun `an existing debit of the same amount keeps the message held`(answer: SchemeAnswer) {
        val id = held()
        val account = checkNotNull(onContext { messages.findById(id) }?.orderingCustomerAccountId)
        debits[account] = listOf(AccountDebit(UUID.randomUUID(), "1250.00".toBigDecimal(), emptyList()))
        val resolution = propose(id, answer)
        assertThatThrownBy { decide(resolution) }.hasStackTraceContaining("reconcile them with finance")
        assertThat(count(UNTOUCHED, id)).isEqualTo(1)
    }

    @Test
    fun `an unrelated debit is stored with the decision and its reason`() {
        val id = held()
        val account = checkNotNull(onContext { messages.findById(id) }?.orderingCustomerAccountId)
        val other = UUID.randomUUID()
        debits[account] = listOf(AccountDebit(other, "1250.00".toBigDecimal(), emptyList()))
        val resolution = propose(id, SchemeAnswer.SENT)
        val named = listOf(UnrelatedDebit(other, "rent, invoice \"12\""))
        onContext {
            service.decide(DecideDispatchResolution(id, resolution.id, true, "checked", true, BEN, named))
        }
        assertThat(onContext { service.list(id) }.single().unrelatedDebits).isEqualTo(named)
        assertThat(count("$MESSAGE and status = 'SENT'", id)).isEqualTo(1)
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class)
    fun `a declined answer is stored and the message stays held`(answer: SchemeAnswer) {
        val id = held()
        val resolution = propose(id, answer)
        val decline = DecideDispatchResolution(id, resolution.id, false, "not in the report", false, BEN)
        onContext { service.decide(decline) }
        val stored = onContext { service.list(id) }.single()
        assertThat(stored.status).isEqualTo(DispatchResolutionStatus.DECLINED)
        assertThat(stored.unrelatedDebits).isEmpty()
        assertThat(count(UNTOUCHED, id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isZero()
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class, names = ["SENT", "NOT_SENT"])
    fun `only a stop left by a refused operator decision is cleared`(answer: SchemeAnswer) {
        val byOperator = held()
        stop(byOperator, "operator-ack")
        decide(propose(byOperator, answer))
        assertThat(count("$MESSAGE and booking_redrive_stopped_at is null", byOperator)).isEqualTo(1)
        assertThat(count(UNTOUCHED, byOperator)).isZero()

        val byHand = held()
        stop(byHand, "manual-handling")
        assertRefusedByTheDatabase(byHand, answer)
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class)
    fun `a message whose booking was proven or waived is never resolved`(answer: SchemeAnswer) {
        listOf(
            "booking_proven_at = now(), booking_transaction_id = id",
            "booking_waived_at = now(), booking_waive_approver = 'ben', booking_waive_reason = 'ticket'",
        ).forEach { booked ->
            val id = held()
            update("update swift_messages set $booked where id = ?", id)
            assertRefusedByTheDatabase(id, answer)
        }
    }

    private fun assertRefusedByTheDatabase(id: UUID, answer: SchemeAnswer) {
        val resolution = propose(id, answer)
        assertThatThrownBy { decide(resolution) }.hasStackTraceContaining("ResourceConflictException")
        assertThat(count(UNTOUCHED, id)).isEqualTo(1)
        assertThat(count(WAITING, id)).isEqualTo(1)
        assertThat(count(EVENT, id)).isZero()
    }

    @Test
    fun `NOT_SENT gives the message back to the checks with a new window`() {
        val id = held()
        decide(propose(id, SchemeAnswer.NOT_SENT))
        assertThat(
            count(
                "$MESSAGE and status = 'VALIDATED' and scheme_dispatched_at is null and debtor_standing_attempts = 0 " +
                    "and debtor_standing_next_at = release_window_started_at",
                id,
            ),
        ).isEqualTo(1)
        assertThat(count(EVENT, id)).isZero()
    }

    @Test
    fun `REFUSED rejects the message with one event`() {
        val id = held()
        decide(propose(id, SchemeAnswer.REFUSED))
        assertThat(onContext { messages.findById(id) }?.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(count(EVENT, id)).isEqualTo(1)
    }

    @Test
    fun `the table itself refuses one person in both roles and any change or removal of a row`() {
        val resolution = propose(held(), SchemeAnswer.NOT_SENT)
        assertNotDeletable(resolution.id)
        val decideAs = "update swift_dispatch_resolutions set status = 'APPROVED', decided_by = '%s', " +
            "decided_by_person = %s, decided_at = now(), decision_note = 'sql' where id = ?"
        listOf("anna" to "'person-ben'", "anna-admin" to "'person-anna'", "ben" to "null").forEach { (by, person) ->
            assertThatThrownBy { update(decideAs.format(by, person), resolution.id) }
                .isInstanceOf(SQLException::class.java)
        }
        update(decideAs.format("ben", "'person-ben'"), resolution.id)
        assertThatThrownBy {
            update("update swift_dispatch_resolutions set evidence_reference = 'other' where id = ?", resolution.id)
        }.isInstanceOf(SQLException::class.java).hasMessageContaining("is final")
        assertNotDeletable(resolution.id)
    }

    private fun assertNotDeletable(id: UUID) {
        assertThatThrownBy { update("delete from swift_dispatch_resolutions where id = ?", id) }
            .isInstanceOf(SQLException::class.java).hasMessageContaining("none is deleted")
    }

    private fun post(id: UUID, key: String): ValidatableResponse = given().contentType("application/json")
        .header("Idempotency-Key", key).body("""{"answer":"SENT","evidenceReference":"report 7"}""")
        .post("/api/v1/swift/$id/dispatch-resolutions").then()

    private fun propose(id: UUID, answer: SchemeAnswer): DispatchResolution = onContext {
        service.propose(ProposeDispatchResolution(id, answer, "report 7", ANNA, UUID.randomUUID().toString()))
    }

    private fun decide(resolution: DispatchResolution): DispatchResolution = onContext {
        service.decide(DecideDispatchResolution(resolution.messageId, resolution.id, true, "checked", true, BEN))
    }

    /** Scheme submission is off in this profile, so the claim is set the way the dispatch does it. */
    private fun held(): UUID {
        val id = UUID.fromString(
            given().contentType("application/json").body(
                """
                {"idempotencyKey":"${UUID.randomUUID()}","messageType":"MT103","senderBic":"OPBKCZPP",
                 "receiverBic":"DEUTDEFF","transactionReference":"DR-HELD","valueDate":"20261022",
                 "currency":"EUR","amountMinorUnits":125000,"orderingCustomerAccount":"DE89370400440532013000",
                 "orderingCustomerAccountId":"${UUID.randomUUID()}","orderingCustomerName":"Alice",
                 "beneficiaryAccount":"GB33BUKB20201555555555","beneficiaryName":"Bob",
                 "chargeCode":"SHA","priority":"NORMAL"}
                """.trimIndent(),
            ).post("/api/v1/swift").then().statusCode(201).extract().path<String>("id"),
        )
        assertThat(onContext { messages.claimSchemeDispatch(id, claimedAt) }).isTrue()
        return id
    }

    private fun stop(id: UUID, reason: String) = update(
        "update swift_messages set booking_redrive_stopped_at = now(), booking_redrive_stop_reason = '$reason' " +
            "where id = ?",
        id,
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

    companion object {
        private val ANNA = StaffIdentity("anna", "person-anna", strongAuth = true)
        private val BEN = StaffIdentity("ben", "person-ben", strongAuth = true)
        private const val CLAIM_AGE_SECONDS = 3_600L
        private const val MESSAGE = "select count(*) from swift_messages where id = ?"
        private const val UNTOUCHED = "$MESSAGE and status = 'VALIDATED' and scheme_dispatched_at is not null"
        private const val WAITING =
            "select count(*) from swift_dispatch_resolutions where message_id = ? and status = 'PROPOSED'"
        private const val EVENT = "select count(*) from swift_outbox where aggregate_id = ?"

        val debits = ConcurrentHashMap<UUID, List<AccountDebit>>()
    }
}
