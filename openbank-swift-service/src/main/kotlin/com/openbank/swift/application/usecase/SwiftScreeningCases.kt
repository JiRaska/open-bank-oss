// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.OpenAmlCaseCommand
import com.openbank.swift.application.port.out.RedriveBackoff
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.port.out.SwiftScreeningCasePort
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What screening found, as the compliance case describes it. */
data class ScreeningStop(
    val verdict: ScreeningCaseVerdict,
    val riskLevel: AmlCaseSeverity,
    val alertCode: String,
    /** What the person who decides must see, one finding each. */
    val details: List<String>,
    val matchedEntity: String? = null,
    val findings: Set<String> = emptySet(),
)

/**
 * The compliance case behind every MT103 that screening stopped (#15724). The stop is stored first.
 *
 * A hold asks for its case with an outbox event, and the decision of two people on that case decides the
 * message: CLEARED sends it through every check again, BLOCKED rejects it. The event is sent again until
 * aml-service reports the case. A rejection opens its case directly, and is tried again until it is open.
 */
@ApplicationScoped
class SwiftScreeningCases(
    private val cases: SwiftScreeningCasePort,
    private val amlCasePort: AmlCasePort,
    private val repo: SwiftRepository,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(SwiftScreeningCases::class.java)

    suspend fun stop(message: SwiftMessage, stop: ScreeningStop) {
        val rejected = stop.verdict == ScreeningCaseVerdict.REJECT
        val recorded = cases.record(
            ScreeningCase(
                id = Ids.newId(),
                messageId = message.id,
                verdict = stop.verdict,
                alertCode = stop.alertCode,
                riskLevel = stop.riskLevel,
                // The event of a hold carries the text, so this table does not keep a copy of it.
                alertDetail = stop.details.joinToString("\n").takeIf { rejected },
                matchedEntity = stop.matchedEntity?.takeIf { rejected },
                findings = stop.findings,
                createdAt = Instant.now(clock),
            ),
        ) { hold -> paymentHeldEvent(objectMapper, message, hold, stop) }
        if (rejected) open(message, recorded)
    }

    /**
     * True when the latest hold of [messageId] for [alertCode] was cleared and its case showed every one of
     * [findings]. An older clearance does not count: a later hold replaced it.
     */
    suspend fun isCleared(messageId: UUID, alertCode: String, findings: Set<String>): Boolean =
        findings.isNotEmpty() && cases.clearedFindings(messageId, alertCode).containsAll(findings)

    /** Opens the cases an earlier attempt could not, and asks again for those of holds. Returns how many are open now. */
    suspend fun openPending(limit: Int): Int = cases.dueUnopened(Instant.now(clock), limit).count { attempt(it) }

    /** One row that fails must not keep the others from their turn, now or in the next batch. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(case: ScreeningCase): Boolean = try {
        if (case.verdict == ScreeningCaseVerdict.HOLD) {
            askAgain(case)
            false
        } else {
            repo.findById(case.messageId)?.let { open(it, case) } ?: false
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        // observed-by: openbank.swift.screening.oldest.age.seconds{state="case-pending"}
        log.errorf(ex, "Screening case %s of SWIFT message %s could not be handled", case.id, case.messageId)
        putBack(case)
        false
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun putBack(case: ScreeningCase) {
        try {
            cases.postpone(case.id, Instant.now(clock).plus(ASK_AGAIN.delayAfter(case.caseAttempts + 1)))
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            // The row stays due; the database is the likely cause and then no other row works either.
            log.errorf(ex, "Screening case %s could not be postponed", case.id)
        }
    }

    /** aml-service reports the case with [caseKey], so nothing has to ask for it any more. */
    suspend fun caseExists(caseKey: String) {
        val (messageId, review) = ScreeningCase.parseHoldKey(caseKey) ?: return
        cases.findHold(messageId, review)?.let { cases.markOpened(it.id, Instant.now(clock)) }
    }

    /** The intake opens one case per key, so a repeated event is harmless if the first one arrives after all. */
    private suspend fun askAgain(hold: ScreeningCase) {
        val payload = checkNotNull(hold.heldEvent) { "hold ${hold.id} has no stored event" }
        // observed-by: openbank.swift.screening.oldest.age.seconds{state="case-pending"}
        log.warnf("No case yet for screening hold %d of SWIFT message %s; asking again", hold.review, hold.messageId)
        cases.postpone(
            hold.id,
            Instant.now(clock).plus(ASK_AGAIN.delayAfter(hold.caseAttempts + 2)),
            heldMessage(hold.messageId, payload),
        )
    }

    /**
     * Takes the decision on the hold case with [caseKey]. A key that names no stored hold is ignored. The
     * caller has checked that the held-payment intake opened the case.
     */
    suspend fun decide(caseKey: String, decision: ScreeningDecisionOutcome) {
        val (messageId, review) = ScreeningCase.parseHoldKey(caseKey) ?: return
        val case = cases.findHold(messageId, review)
        if (case == null) {
            log.warnf("Decision %s names no screening hold of this rail; ignored", decision)
            return
        }
        if (case.decision != null) return
        if (decision == ScreeningDecisionOutcome.BLOCKED) rejectHeld(messageId)
        val written = cases.decide(case.id, decision, Instant.now(clock))
        log.infof("Screening hold %d of SWIFT message %s: %s (written=%s)", review, messageId, decision, written)
    }

    private suspend fun rejectHeld(messageId: UUID) {
        val message = repo.findById(messageId) ?: return
        val rejected = message.copy(
            status = SwiftStatus.REJECTED,
            rejectionReason = SwiftService.SANCTIONS_REJECTION_REASON,
            updatedAt = Instant.now(clock),
        )
        // Conditional: a message that was already decided or handed to the scheme stays as it is.
        repo.rejectUndispatched(
            rejected,
            swiftStatusChangedEvent(objectMapper, rejected),
            customerRejectionNotice(objectMapper, rejected, CustomerRejection.SCREENING),
        )
    }

    /** The verdict stands whatever happens here: a failure is stored and tried again. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun open(message: SwiftMessage, case: ScreeningCase): Boolean {
        val accountId = message.orderingCustomerAccountId
        try {
            // aml-service requires an account. An MT103 without one is refused at creation.
            checkNotNull(accountId) { "no orderingCustomerAccountId" }
            amlCasePort.openCase(
                OpenAmlCaseCommand(
                    idempotencyKey = case.caseKey,
                    messageId = message.id,
                    orderingCustomerAccountId = accountId,
                    customerReference = "${message.orderingCustomerName.orEmpty()} / ${message.transactionReference}",
                    riskLevel = case.riskLevel,
                    alertCode = case.alertCode,
                    alertDetail = case.alertDetail,
                    matchedEntity = case.matchedEntity,
                ),
            )
            cases.markOpened(case.id, Instant.now(clock))
            return true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            // observed-by: openbank.swift.screening.oldest.age.seconds{state="case-pending"}
            log.errorf(ex, "AML case (%s) for SWIFT message %s not opened; will retry", case.alertCode, message.id)
            cases.postpone(case.id, Instant.now(clock).plus(BACKOFF.delayAfter(case.caseAttempts + 1)))
            return false
        }
    }

    private companion object {
        /** The attempt count only sets the delay; a case is retried until it is open. */
        val BACKOFF = RedriveBackoff(Duration.ofMinutes(1), Duration.ofMinutes(15), Int.MAX_VALUE)

        /** Slower, because every reader of the topic sees the event. The table sets the first delay. */
        val ASK_AGAIN = RedriveBackoff(Duration.ofMinutes(5), Duration.ofHours(1), Int.MAX_VALUE)
    }
}

/**
 * Asks aml-service for the case of a hold. The shape is the one every payment rail sends (ADR-0374).
 * It names no customer: the message is on record under [SwiftMessage.id], and the evidence holds list
 * entries only. The person who created the message is named so that they cannot decide its hold.
 */
private fun paymentHeldEvent(
    objectMapper: ObjectMapper,
    message: SwiftMessage,
    hold: ScreeningCase,
    stop: ScreeningStop,
): SwiftOutboxMessage {
    val evidence = stop.details.withIndex().associate { (index, line) -> "finding_${index + 1}" to line } +
        listOfNotNull(stop.matchedEntity?.let { "sanctions_matched_entity" to it })
    return heldMessage(
        message.id,
        objectMapper.writeValueAsString(
            mapOf(
                "eventType" to "PAYMENT_HELD",
                "sourceService" to SwiftService.SOURCE_SERVICE,
                "paymentId" to message.id.toString(),
                "rail" to ScreeningCase.RAIL,
                "caseKey" to hold.caseKey,
                "review" to hold.review,
                // An MT103 without an ordering account is refused at creation.
                "debtorAccountId" to checkNotNull(message.orderingCustomerAccountId).toString(),
                "customerReference" to message.transactionReference.take(MAX_REFERENCE),
                "initiatedBy" to (message.createdBy ?: UNKNOWN_CREATOR),
                "initiatorPersonId" to message.createdByPerson,
                "reasons" to listOf(stop.alertCode),
                "steps" to listOf(
                    mapOf(
                        "step" to "SANCTIONS",
                        "outcome" to "DECIDED",
                        "decision" to "HOLD",
                        "reason" to stop.alertCode,
                        "evidence" to evidence,
                    ),
                ),
                "heldAt" to hold.createdAt.toString(),
                "occurredAt" to hold.createdAt.toString(),
            ),
        ),
    )
}

private fun heldMessage(messageId: UUID, payload: String) =
    SwiftOutboxMessage(aggregateId = messageId, eventType = "swift.payment.held", payload = payload)

/** For a message without a stored creator. An account without a person id: aml-service then accepts no decision. */
private const val UNKNOWN_CREATOR = "unknown"

/** The longest reference the held-payment intake accepts. */
private const val MAX_REFERENCE = 128
