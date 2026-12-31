// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.governance.StaffIdentity
import com.openbank.swift.application.port.out.AccountDebit
import com.openbank.swift.application.port.out.AccountDebitPort
import com.openbank.swift.application.port.out.AccountDebitsUnavailableException
import com.openbank.swift.application.port.out.DispatchDecision
import com.openbank.swift.application.port.out.DispatchResolutionPort
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.DispatchResolutionStatus
import com.openbank.swift.domain.model.SchemeAnswer
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.domain.model.UnrelatedDebit
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** #15724: two people, evidence, and no second debit. */
class SwiftDispatchResolutionServiceTest {
    private val now = Instant.parse("2026-05-27T10:00:00Z")
    private val claimedAt = now.minus(Duration.ofHours(1))
    private val createdAt = claimedAt.minus(Duration.ofMinutes(5))
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private var message = message()
    private var debits: () -> List<AccountDebit> = { emptyList() }
    private val searchedSince = mutableListOf<Instant>()
    private val audited = mutableListOf<AuditEvent>()
    private val store = Store()
    private val repo = mockk<SwiftRepository>().also { coEvery { it.findById(any()) } answers { message } }
    private val service = SwiftDispatchResolutionService(
        store,
        repo,
        object : AccountDebitPort {
            override suspend fun debitsSince(accountId: UUID, since: Instant): List<AccountDebit> {
                assertThat(accountId).isEqualTo(message.orderingCustomerAccountId)
                searchedSince += since
                return debits()
            }
        },
        object : AuditEventPublisher {
            override suspend fun publish(event: AuditEvent) {
                audited += event
            }
        },
        mapper,
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `an accepted message is approved by a second person and published as SENT`(): Unit = runBlocking {
        val proposed = propose(SchemeAnswer.SENT)
        assertThat(proposed.schemeDispatchedAt).isEqualTo(claimedAt)
        debits = { listOf(AccountDebit(UUID.randomUUID(), BigDecimal("99.00"), listOf("rent"))) }
        assertThat(decide(proposed).status).isEqualTo(DispatchResolutionStatus.APPROVED)
        assertThat(store.published.single()?.payload).contains("\"SENT\"")
        assertThat(audited.map { it.operation to it.actorId }).containsExactly(
            "swift.dispatch-resolution.propose" to "anna",
            "swift.dispatch-resolution.decide" to "ben",
        )
        // Repeating the decision changes nothing, and makes good an audit event that was not published.
        audited.clear()
        decide(proposed)
        assertThat(store.published).hasSize(1)
        assertThat(audited.map { it.operation }).containsExactly("swift.dispatch-resolution.decide")
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class, names = ["SENT", "NOT_SENT"])
    fun `a debit with the amount or a reference of the payment refuses the answer and is audited`(
        answer: SchemeAnswer,
    ) {
        val proposed = propose(answer)
        listOf(
            AccountDebit(UUID.randomUUID(), BigDecimal("10.0"), emptyList()),
            AccountDebit(UUID.randomUUID(), BigDecimal("99.00"), listOf("manual trx-held")),
            AccountDebit(UUID.randomUUID(), BigDecimal("99.00"), listOf("for ${message.id}")),
            AccountDebit(null, null, emptyList()),
        ).forEach { found ->
            debits = { listOf(found) }
            assertThatThrownBy { decide(proposed) }.isInstanceOfSatisfying(ResourceConflictException::class.java) {
                assertThat(it.code).isEqualTo(SwiftDispatchResolutionService.ALREADY_DEBITED)
            }
            assertThat(audited.last().result).isEqualTo(AuditResult.DENIED)
        }
        assertThat(store.published).isEmpty()
    }

    @Test
    fun `a debit named as unrelated no longer refuses the answer, every other one still does`() {
        val first = AccountDebit(UUID.randomUUID(), BigDecimal("10.00"), listOf("rent"))
        val second = AccountDebit(UUID.randomUUID(), BigDecimal("10.00"), listOf("energy"))
        debits = { listOf(first, second) }
        val proposed = propose(SchemeAnswer.SENT)
        assertThatThrownBy { decide(proposed, unrelated = listOf(first.unrelated())) }
            .isInstanceOf(ResourceConflictException::class.java)
            .hasMessageContaining(second.transactionId.toString())
            .hasMessageNotContaining(first.transactionId.toString())

        val both = listOf(first.unrelated(), second.unrelated())
        assertThat(decide(proposed, unrelated = both).unrelatedDebits).isEqualTo(both)
        assertThat(audited.last().payload["unrelatedDebits"])
            .isEqualTo(listOf(first.transactionId.toString(), second.transactionId.toString()))
        assertThat(store.published).hasSize(1)
    }

    @Test
    fun `a debit that carries the message id or was not found cannot be named as unrelated`() {
        val own = AccountDebit(UUID.randomUUID(), BigDecimal("10.00"), listOf("for ${message.id}"))
        debits = { listOf(own) }
        val proposed = propose(SchemeAnswer.NOT_SENT)
        assertThatThrownBy { decide(proposed, unrelated = listOf(own.unrelated())) }
            .isInstanceOfSatisfying(ResourceConflictException::class.java) {
                assertThat(it.code).isEqualTo(SwiftDispatchResolutionService.ALREADY_DEBITED)
            }
        debits = { listOf(AccountDebit(UUID.randomUUID(), BigDecimal("99.00"), listOf("rent"))) }
        val stranger = UnrelatedDebit(UUID.randomUUID(), "another payment")
        assertThatThrownBy { decide(proposed, unrelated = listOf(stranger)) }
            .isInstanceOf(ResourceConflictException::class.java)
        assertThat(store.published).isEmpty()
    }

    @Test
    fun `an unrelated debit needs a reason, once, and only for an approval that books`() {
        val debit = UnrelatedDebit(UUID.randomUUID(), "another payment")
        val sent = propose(SchemeAnswer.SENT)
        val refused = propose(SchemeAnswer.REFUSED)
        listOf<() -> Unit>(
            { decide(sent, unrelated = listOf(debit.copy(reason = " "))) },
            { decide(sent, unrelated = listOf(debit, debit)) },
            { decide(sent, unrelated = List(21) { debit.copy(transactionId = UUID.randomUUID()) }) },
            { decide(sent, approve = false, unrelated = listOf(debit)) },
            { decide(refused, unrelated = listOf(debit)) },
        ).forEach { assertThatThrownBy(it).isInstanceOf(IllegalArgumentException::class.java) }
        assertThat(store.published).isEmpty()
    }

    @Test
    fun `the person who created the message never decides, under whichever account`() {
        message = message.copy(createdBy = "carl", createdByPerson = "person-carl")
        val proposed = propose(SchemeAnswer.NOT_SENT)
        listOf("carl" to "other", "carl-admin" to "person-carl").forEach { (actor, person) ->
            listOf(true, false).forEach { approve ->
                assertThatThrownBy { decide(proposed, actor = actor, approve = approve, person = person) }
                    .isInstanceOf(SelfApprovalNotAllowedException::class.java)
            }
        }
        assertThat(store.published).isEmpty()
        assertThat(decide(proposed).status).isEqualTo(DispatchResolutionStatus.APPROVED)
    }

    @Test
    fun `one person with two accounts cannot decide on their own proposal, neither yes nor no`() {
        val proposed = propose(SchemeAnswer.NOT_SENT)
        listOf(true, false).forEach { approve ->
            assertThatThrownBy { decide(proposed, actor = "anna-admin", approve = approve, person = "person-anna") }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        assertThat(store.published).isEmpty()
        val decided = decide(proposed)
        assertThat(decided.proposedByPerson to decided.decidedByPerson).isEqualTo("person-anna" to "person-ben")
    }

    @Test
    fun `an account without a person id proposes and decides nothing, and a decision needs a second factor`() {
        assertThatThrownBy { propose(SchemeAnswer.SENT, person = null) }
            .isInstanceOf(ResourceConflictException::class.java).hasMessageContaining("person id")
        val proposed = propose(SchemeAnswer.NOT_SENT)
        listOf(true, false).forEach { approve ->
            assertThatThrownBy { decide(proposed, approve = approve, person = null) }
                .isInstanceOf(ResourceConflictException::class.java).hasMessageContaining("person id")
            assertThatThrownBy { decide(proposed, approve = approve, strongAuth = false) }
                .isInstanceOf(ResourceConflictException::class.java).hasMessageContaining("second factor")
        }
        assertThat(store.published).isEmpty()
    }

    @Test
    fun `nobody decides while the person who created the message is unknown, a machine is no person`() {
        val proposed = propose(SchemeAnswer.NOT_SENT)
        listOf(null, "carl").forEach { creator ->
            message = message.copy(createdBy = creator, createdByPerson = null)
            assertThatThrownBy { decide(proposed) }
                .isInstanceOf(ResourceConflictException::class.java).hasMessageContaining("not known")
        }
        assertThat(store.published).isEmpty()
        message = message.copy(createdBy = "service-account-openbank-edge", createdByPerson = null)
        assertThat(decide(proposed).status).isEqualTo(DispatchResolutionStatus.APPROVED)
    }

    private fun AccountDebit.unrelated() = UnrelatedDebit(checkNotNull(transactionId), "another payment")

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class, names = ["SENT", "NOT_SENT"])
    fun `the answer is refused while the debits are unknown or nobody checked for a manual payment`(
        answer: SchemeAnswer,
    ) {
        val proposed = propose(answer)
        assertThatThrownBy { decide(proposed, noManualBooking = false) }
            .isInstanceOf(IllegalArgumentException::class.java)
        debits = { throw AccountDebitsUnavailableException("down") }
        assertThatThrownBy { decide(proposed) }.isInstanceOfSatisfying(ResourceConflictException::class.java) {
            assertThat(it.code).isEqualTo(SwiftDispatchResolutionService.DEBIT_CHECK_UNAVAILABLE)
        }
        assertThat(store.published).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(SchemeAnswer::class, names = ["SENT", "NOT_SENT"])
    fun `the debits are searched from the creation, because an earlier submission may have been reopened`(
        answer: SchemeAnswer,
    ) {
        decide(propose(answer))
        assertThat(searchedSince).containsExactly(createdAt)
    }

    @Test
    fun `NOT_SENT changes no status, REFUSED publishes REJECTED and needs no debits`() {
        decide(propose(SchemeAnswer.NOT_SENT))
        assertThat(store.published.last()).isNull()
        debits = { error("not asked") }
        decide(propose(SchemeAnswer.REFUSED), noManualBooking = false)
        assertThat(store.published.last()?.payload).contains("\"REJECTED\"")
        assertThat(store.notices).containsOnlyNulls()
    }

    @Test
    fun `the customer is told when the scheme refused the payment, and only then`() {
        message = message.copy(customerPartyId = UUID.randomUUID())
        decide(propose(SchemeAnswer.REFUSED), approve = false)
        decide(propose(SchemeAnswer.NOT_SENT))
        decide(propose(SchemeAnswer.SENT))
        assertThat(store.notices).hasSize(3).containsOnlyNulls()

        decide(propose(SchemeAnswer.REFUSED))
        assertThat(store.notices.last()?.eventType).isEqualTo(CUSTOMER_NOTICE_EVENT_TYPE)
        assertThat(store.notices.last()?.aggregateId).isEqualTo(message.id)
    }

    @Test
    fun `nobody decides on their own proposal, neither yes nor no`() {
        val proposed = propose(SchemeAnswer.NOT_SENT)
        listOf(true, false).forEach { approve ->
            assertThatThrownBy { decide(proposed, actor = "anna", approve = approve) }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        assertThat(store.published).isEmpty()
    }

    @Test
    fun `a declined proposal applies nothing and cannot be approved later`() {
        val proposed = propose(SchemeAnswer.SENT)
        debits = { error("not asked") }
        assertThat(decide(proposed, approve = false).status).isEqualTo(DispatchResolutionStatus.DECLINED)
        assertThat(store.published).containsExactly(null)
        assertThatThrownBy { decide(proposed) }.isInstanceOf(ResourceConflictException::class.java)
    }

    @Test
    fun `an answer about an earlier submission is not applied to a later one`() {
        val proposed = propose(SchemeAnswer.NOT_SENT)
        message = message.copy(schemeDispatchedAt = claimedAt.plusSeconds(1))
        assertThatThrownBy { decide(proposed) }.isInstanceOf(ResourceConflictException::class.java)
    }

    @Test
    fun `only a held MT103 can be resolved, and only after the submission has surely ended`() {
        val open = message
        listOf(
            open.copy(schemeDispatchedAt = null),
            open.copy(schemeDispatchedAt = now.minus(DispatchResolution.MIN_CLAIM_AGE).plusSeconds(1)),
            open.copy(messageType = SwiftMessageType.MT202),
            open.copy(status = SwiftStatus.SENT),
            open.copy(status = SwiftStatus.COMPLETED),
            open.copy(status = SwiftStatus.REJECTED),
        ).forEach {
            message = it
            assertThatThrownBy { propose(SchemeAnswer.SENT) }.isInstanceOf(ResourceConflictException::class.java)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["service-account-openbank-services", "agent:ops", ""])
    fun `a machine can neither propose nor decide`(actor: String) {
        assertThatThrownBy { propose(SchemeAnswer.SENT, actor) }.isInstanceOf(ResourceConflictException::class.java)
        val proposed = propose(SchemeAnswer.SENT)
        assertThatThrownBy { decide(proposed, actor = actor) }.isInstanceOf(ResourceConflictException::class.java)
    }

    @Test
    fun `evidence is required and a resolution belongs to its message`() {
        assertThatThrownBy {
            runBlocking {
                service.propose(ProposeDispatchResolution(message.id, SchemeAnswer.SENT, "  ", staff("anna"), "key"))
            }
        }.isInstanceOf(IllegalArgumentException::class.java)
        val proposed = propose(SchemeAnswer.SENT)
        assertThatThrownBy {
            runBlocking {
                service.decide(
                    DecideDispatchResolution(UUID.randomUUID(), proposed.id, true, "checked", true, staff("ben")),
                )
            }
        }.isInstanceOf(ResourceNotFoundException::class.java)
    }

    private fun staff(account: String, person: String? = "person-$account", strongAuth: Boolean = true) =
        StaffIdentity(account, person, strongAuth)

    private fun propose(
        answer: SchemeAnswer,
        actor: String = "anna",
        person: String? = "person-$actor",
    ): DispatchResolution = runBlocking {
        val key = UUID.randomUUID().toString()
        service.propose(ProposeDispatchResolution(message.id, answer, "report 7", staff(actor, person), key))
    }

    private fun decide(
        proposed: DispatchResolution,
        actor: String = "ben",
        approve: Boolean = true,
        noManualBooking: Boolean = true,
        unrelated: List<UnrelatedDebit> = emptyList(),
        person: String? = "person-$actor",
        strongAuth: Boolean = true,
    ): DispatchResolution = runBlocking {
        service.decide(
            DecideDispatchResolution(
                message.id,
                proposed.id,
                approve,
                "checked",
                noManualBooking,
                staff(actor, person, strongAuth),
                unrelated,
            ),
        )
    }

    /** The database rules are covered by `SwiftDispatchResolutionIT`. */
    private class Store : DispatchResolutionPort {
        val stored = linkedMapOf<UUID, DispatchResolution>()
        val published = mutableListOf<SwiftOutboxMessage?>()
        val notices = mutableListOf<SwiftOutboxMessage?>()

        override suspend fun propose(resolution: DispatchResolution, key: String) =
            resolution.also { stored[it.id] = it }

        override suspend fun find(id: UUID) = stored[id]

        override suspend fun listFor(messageId: UUID) = stored.values.filter { it.messageId == messageId }

        override suspend fun decide(
            id: UUID,
            decision: DispatchDecision,
            outbox: SwiftOutboxMessage?,
            notice: SwiftOutboxMessage?,
        ) = stored.getValue(id).copy(
            status = decision.status,
            decidedBy = decision.by,
            decidedByPerson = decision.byPerson,
            decidedAt = decision.at,
            decisionNote = decision.note,
            unrelatedDebits = decision.unrelatedDebits,
        ).also {
            stored[id] = it
            published += outbox
            notices += notice
        }
    }

    private fun message() = SwiftMessage(
        id = UUID.randomUUID(),
        idempotencyKey = "idem-resolution",
        messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH",
        receiverBic = "IJKLMNOP",
        transactionReference = "TRX-HELD",
        relatedReference = null,
        valueDate = "20260527",
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = UUID.randomUUID(),
        orderingCustomerName = "Alice",
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = null,
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
        status = SwiftStatus.VALIDATED,
        rawMt = null,
        ackReceivedAt = null,
        rejectionReason = null,
        createdAt = createdAt,
        updatedAt = claimedAt,
        schemeDispatchedAt = claimedAt,
        createdBy = "carl",
        createdByPerson = "person-carl",
    )
}
