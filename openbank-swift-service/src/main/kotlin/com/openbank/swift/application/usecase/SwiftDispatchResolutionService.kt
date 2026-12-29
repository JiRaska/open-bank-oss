// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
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
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.domain.model.UnrelatedDebit
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

data class ProposeDispatchResolution(
    val messageId: UUID,
    val answer: SchemeAnswer,
    val evidenceReference: String,
    val actor: StaffIdentity,
    val idempotencyKey: String,
)

data class DecideDispatchResolution(
    val messageId: UUID,
    val resolutionId: UUID,
    val approve: Boolean,
    val note: String,
    /** The decider also checked that nobody booked or sent the payment by hand, which no service can see. */
    val noManualBooking: Boolean,
    val actor: StaffIdentity,
    /** Debits that look like this payment and that the decider found to be other ones. */
    val unrelatedDebits: List<UnrelatedDebit> = emptyList(),
)

/**
 * Ends the hold of an MT103 that may have been sent (#15724): one person records what the scheme
 * answered, a different one approves it. The four-eyes rule compares persons and accounts
 * ([requireAnotherPerson]) and a table constraint does the same, whatever the policy says.
 *
 * SENT and NOT_SENT both end in a booking, so they are refused while a debit that looks like this payment
 * exists on the ordering account, and also while that cannot be established. The decider may name such a
 * debit as unrelated, with a reason that is stored with the decision; one that names this message never is.
 *
 * The stored row is the lasting record of who said what. The audit event follows it, and repeating a request
 * publishes the event again, so a failed publication is made good by the retry it causes.
 */
@ApplicationScoped
class SwiftDispatchResolutionService(
    private val resolutions: DispatchResolutionPort,
    private val repo: SwiftRepository,
    private val debits: AccountDebitPort,
    private val audit: AuditEventPublisher,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    suspend fun propose(command: ProposeDispatchResolution): DispatchResolution {
        val person = requirePerson(command.actor)
        val evidence = text("evidenceReference", command.evidenceReference)
        val message = message(command.messageId)
        val now = now()
        val stored = resolutions.propose(
            DispatchResolution(
                id = Ids.newId(),
                messageId = message.id,
                answer = command.answer,
                evidenceReference = evidence,
                schemeDispatchedAt = openClaimOf(message, now),
                status = DispatchResolutionStatus.PROPOSED,
                proposedBy = command.actor.account,
                proposedByPerson = person,
                proposedAt = now,
            ),
            command.idempotencyKey,
        )
        record("swift.dispatch-resolution.propose", stored, command.actor.account)
        return stored
    }

    suspend fun list(messageId: UUID): List<DispatchResolution> = resolutions.listFor(message(messageId).id)

    suspend fun decide(command: DecideDispatchResolution): DispatchResolution {
        val person = requirePerson(command.actor)
        val note = text("note", command.note)
        val proposed = resolution(command)
        val now = now()
        requireAnotherPerson(command.actor, proposed, message(proposed.messageId), now)
        val unrelated = unrelatedDebits(command, proposed.answer)
        val status = if (command.approve) DispatchResolutionStatus.APPROVED else DispatchResolutionStatus.DECLINED
        if (proposed.status != DispatchResolutionStatus.PROPOSED) {
            // The same person repeating the same decision gets its result; nothing is applied twice.
            if (proposed.status == status && proposed.decidedBy == command.actor.account) {
                record("swift.dispatch-resolution.decide", proposed, command.actor.account)
                return proposed
            }
            throw ResourceConflictException("The resolution is already ${proposed.status}")
        }
        val applied = if (command.approve) prepare(proposed, command, now) else null
        val decision = DispatchDecision(status, command.actor.account, person, now, note, unrelated)
        val decided = resolutions.decide(proposed.id, decision, applied?.event, applied?.notice)
        record("swift.dispatch-resolution.decide", decided, command.actor.account)
        return decided
    }

    /** Checks that the answer can be applied, and returns the rows it causes, if any. */
    private suspend fun prepare(
        proposed: DispatchResolution,
        command: DecideDispatchResolution,
        now: Instant,
    ): AppliedAnswer? {
        val message = message(proposed.messageId)
        if (openClaimOf(message, now) != proposed.schemeDispatchedAt) {
            throw ResourceConflictException("The message was submitted again since the proposal")
        }
        return when (proposed.answer) {
            SchemeAnswer.SENT -> {
                refuseIfPaidByHand(message, proposed, command)
                AppliedAnswer(objectMapper.statusEvent(message, SwiftStatus.SENT, now))
            }

            // The scheme rejected it; the two people only recorded that. So the customer is told as usual.
            SchemeAnswer.REFUSED -> AppliedAnswer(
                objectMapper.statusEvent(message, SwiftStatus.REJECTED, now),
                customerRejectionNotice(objectMapper, message, CustomerRejection.SCHEME),
            )

            SchemeAnswer.NOT_SENT -> {
                refuseIfPaidByHand(message, proposed, command)
                null
            }
        }
    }

    /**
     * SENT books the payment and NOT_SENT submits and then books it, so both would debit the customer twice
     * if somebody has already paid it by hand. The search starts at the creation of the message, because an
     * earlier submission may have been reopened and only the latest claim is stored.
     */
    private suspend fun refuseIfPaidByHand(
        message: SwiftMessage,
        proposed: DispatchResolution,
        command: DecideDispatchResolution,
    ) {
        require(command.noManualBooking) {
            "noManualBooking must be true: check first that nobody booked or sent this payment by hand"
        }
        val account = message.orderingCustomerAccountId
            ?: throw ResourceConflictException("The message names no ordering account, so it cannot be booked")
        val similar = debitsSince(account, message.createdAt).filter { it.looksLike(message) }
        val named = namedAmong(similar, command)
        val open = similar.filter { it.transactionId !in named || it.names(message) }
        if (open.isEmpty()) return
        record("swift.dispatch-resolution.decide", proposed, command.actor.account, AuditResult.DENIED)
        val shown = open.take(DispatchResolution.MAX_UNRELATED).joinToString { "${it.transactionId ?: "without id"}" }
        throw ResourceConflictException(
            "The ordering account already has ${open.size} debits that look like this payment " +
                "(transactions $shown); reconcile them with finance",
            ALREADY_DEBITED,
        )
    }

    private suspend fun debitsSince(account: UUID, since: Instant): List<AccountDebit> = try {
        debits.debitsSince(account, since)
    } catch (ex: AccountDebitsUnavailableException) {
        throw ResourceConflictException(
            "Whether the customer was already debited could not be established; try again",
            DEBIT_CHECK_UNAVAILABLE,
            ex,
        )
    }

    private suspend fun resolution(command: DecideDispatchResolution): DispatchResolution =
        resolutions.find(command.resolutionId)?.takeIf { it.messageId == command.messageId }
            ?: throw ResourceNotFoundException("Dispatch resolution not found")

    private suspend fun message(id: UUID): SwiftMessage =
        repo.findById(id) ?: throw ResourceNotFoundException("SWIFT message not found: $id")

    /** Timestamps are compared with stored ones, so they carry the precision of the database. */
    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    private suspend fun record(
        operation: String,
        resolution: DispatchResolution,
        actor: String,
        result: AuditResult = AuditResult.SUCCESS,
    ) = audit.publish(
        AuditEvent(
            actorId = actor,
            actorType = "HUMAN",
            operation = operation,
            resourceType = "swift-message",
            resourceId = resolution.messageId.toString(),
            timestamp = now(),
            result = result,
            payload = mapOf(
                "resolutionId" to resolution.id.toString(),
                "answer" to resolution.answer.name,
                "status" to resolution.status.name,
                "unrelatedDebits" to resolution.unrelatedDebits.map { it.transactionId.toString() },
            ),
        ),
    )

    companion object {
        const val ALREADY_DEBITED = "ALREADY_DEBITED"
        const val DEBIT_CHECK_UNAVAILABLE = "DEBIT_CHECK_UNAVAILABLE"
    }
}

/** The outbox rows of an approved answer. */
private data class AppliedAnswer(val event: SwiftOutboxMessage, val notice: SwiftOutboxMessage? = null)

private fun ObjectMapper.statusEvent(message: SwiftMessage, status: SwiftStatus, now: Instant) =
    swiftStatusChangedEvent(this, message.copy(status = status, updatedAt = now))

/** The claim time of [message], if the scheme's answer to it is really open. */
private fun openClaimOf(message: SwiftMessage, now: Instant): Instant {
    val claimedAt = message.schemeDispatchedAt
    if (message.messageType != SwiftMessageType.MT103 || message.status != SwiftStatus.VALIDATED || claimedAt == null) {
        throw ResourceConflictException("SWIFT message ${message.id} is not waiting for an answer of the scheme")
    }
    if (claimedAt.isAfter(now.minus(DispatchResolution.MIN_CLAIM_AGE))) {
        throw ResourceConflictException("SWIFT message ${message.id} was submitted too recently to be resolved")
    }
    return claimedAt
}

private fun unrelatedDebits(command: DecideDispatchResolution, answer: SchemeAnswer): List<UnrelatedDebit> {
    val named = command.unrelatedDebits
    require(named.isEmpty() || (command.approve && answer != SchemeAnswer.REFUSED)) {
        "unrelatedDebits belongs only to the approval of an answer that ends in a booking"
    }
    require(named.size <= DispatchResolution.MAX_UNRELATED) {
        "unrelatedDebits names more than ${DispatchResolution.MAX_UNRELATED} debits"
    }
    require(named.distinctBy { it.transactionId }.size == named.size) { "unrelatedDebits names a debit twice" }
    return named.map { it.copy(reason = text("unrelatedDebits.reason", it.reason)) }
}

/** The transactions [command] names. One that is not in [similar] is a mistake or from an old list: look again. */
private fun namedAmong(similar: List<AccountDebit>, command: DecideDispatchResolution): Set<UUID> {
    val named = command.unrelatedDebits.map { it.transactionId }.toSet()
    val unknown = named - similar.mapNotNull { it.transactionId }.toSet()
    if (unknown.isEmpty()) return named
    throw ResourceConflictException("Not a debit that looks like this payment: ${unknown.joinToString()}")
}

/** The debit carries the id of the message, so it cannot be an unrelated one. */
private fun AccountDebit.names(message: SwiftMessage): Boolean =
    texts.any { it.contains(message.id.toString(), ignoreCase = true) }

/** Any one sign is enough: a wrong refusal costs a phone call, a missed one debits the customer twice. */
private fun AccountDebit.looksLike(message: SwiftMessage): Boolean {
    if (amount == null || amount.compareTo(message.amount.amount) == 0) return true
    val signs = listOfNotNull(
        message.id.toString(),
        message.transactionReference,
        message.remittanceInfo?.takeIf { it.isNotBlank() },
    )
    return texts.any { text -> signs.any { text.contains(it, ignoreCase = true) } }
}

private fun text(name: String, value: String): String = value.trim().also {
    require(it.length in DispatchResolution.MIN_TEXT..DispatchResolution.MAX_TEXT) {
        "$name must have ${DispatchResolution.MIN_TEXT} to ${DispatchResolution.MAX_TEXT} characters"
    }
}
