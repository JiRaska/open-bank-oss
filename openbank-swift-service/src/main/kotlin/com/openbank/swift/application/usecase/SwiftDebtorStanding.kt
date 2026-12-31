// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.swift.application.port.out.AccountStandingPort
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.application.port.out.DebtorStandingOutcome
import com.openbank.swift.application.port.out.RedriveBackoff
import com.openbank.swift.application.port.out.SwiftDebtorStandingMetrics
import com.openbank.swift.application.port.out.SwiftDebtorStandingRetryPort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * The last check before an MT103 is claimed for the scheme (#15724, ADR-0374): may the ordering
 * customer's account be debited right now? Only a definite yes lets the message go. A definite no
 * rejects it unsent. No answer keeps it VALIDATED and schedules a bounded retry, and a message
 * still without an answer after the last retry is rejected unsent.
 *
 * Bank-own transfers (pacs.009) debit no customer account and do not pass through here.
 */
@ApplicationScoped
class SwiftDebtorStanding(
    private val standing: AccountStandingPort,
    private val retry: SwiftDebtorStandingRetryPort,
    private val repo: SwiftRepository,
    private val metrics: SwiftDebtorStandingMetrics,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val policy: DebtorStandingRetryPolicy,
) {
    private val log = Logger.getLogger(SwiftDebtorStanding::class.java)

    /** Null when [message] may go to the scheme; otherwise the message as it now stands, unsent. */
    suspend fun stop(message: SwiftMessage): SwiftMessage? {
        val answer = message.orderingCustomerAccountId?.let { standing.debtorStanding(it) } ?: DebtorStanding.REFUSED
        return when (answer) {
            DebtorStanding.ALLOWED -> {
                metrics.record(DebtorStandingOutcome.ALLOWED)
                null
            }

            DebtorStanding.REFUSED -> reject(
                message,
                REJECTION_REASON,
                DebtorStandingOutcome.REFUSED,
                CustomerRejection.ACCOUNT_STANDING,
            )

            DebtorStanding.UNAVAILABLE -> defer(message)
        }
    }

    /** Ends the retries: no answer was obtained, so [message] is rejected without being sent. */
    suspend fun exhaust(message: SwiftMessage): SwiftMessage =
        reject(message, NO_ANSWER_REASON, DebtorStandingOutcome.EXHAUSTED, CustomerRejection.NO_STANDING_ANSWER)

    /** The submission provably never left: the claim goes and the next check is scheduled in one write. */
    suspend fun reopen(id: UUID) {
        retry.reopen(id, Instant.now(clock), policy.toBackoff())
        metrics.record(DebtorStandingOutcome.REOPENED)
    }

    /**
     * A fault of this service kept [id] from being submitted. The claim goes and the message starts over with
     * all its retries, so such a fault rejects nobody. Only a value date that is too old still ends it.
     */
    suspend fun restart(id: UUID) {
        val now = Instant.now(clock)
        retry.restart(id, now, now.plus(policy.longestDelay))
        metrics.record(DebtorStandingOutcome.MESSAGE_CHECK_FAILED)
    }

    fun leaseUntil(now: Instant): Instant = policy.leaseUntil(now)

    private suspend fun defer(message: SwiftMessage): SwiftMessage {
        metrics.record(DebtorStandingOutcome.UNAVAILABLE)
        val outcome = retry.defer(message.id, Instant.now(clock), policy.toBackoff())
        if (outcome?.exhausted == true) return exhaust(message)
        log.warnf("SWIFT message %s not sent: no debtor standing answer; next check at %s", message.id, outcome?.nextAt)
        return repo.findById(message.id) ?: message
    }

    private suspend fun reject(
        message: SwiftMessage,
        reason: String,
        outcome: DebtorStandingOutcome,
        cause: CustomerRejection,
    ): SwiftMessage {
        val rejected = message.copy(
            status = SwiftStatus.REJECTED,
            rejectionReason = reason,
            updatedAt = Instant.now(clock),
        )
        val stored = repo.rejectUndispatched(
            rejected,
            swiftStatusChangedEvent(objectMapper, rejected),
            customerRejectionNotice(objectMapper, rejected, cause),
        )
        if (stored.status == SwiftStatus.REJECTED) {
            metrics.record(outcome)
            log.warnf("SWIFT message %s rejected unsent (debtor standing: %s)", message.id, outcome.label)
        } else {
            log.warnf("SWIFT message %s was already %s; not rejected", message.id, stored.status)
        }
        return stored
    }

    companion object {
        /**
         * The same text for every refusal. It reaches the customer, so it must not say whether the
         * account is restricted, closed or unknown.
         */
        const val REJECTION_REASON = "PAYMENT_NOT_EXECUTED"

        /** The account could not be checked, or the scheme not reached, in time: a technical problem, not a finding about the customer. */
        const val NO_ANSWER_REASON = "TECHNICAL_ERROR"
    }
}

/**
 * Retry bounds of the standing check: `max-retries` checks after the first one, and never later than
 * `deadline` after the message was created. Whichever comes first ends in a rejection.
 */
@ApplicationScoped
class DebtorStandingRetryPolicy(
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.backoff-base", defaultValue = "PT1M")
    private val base: Duration,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.backoff-max", defaultValue = "PT4M")
    private val max: Duration,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.max-retries", defaultValue = "3")
    private val maxRetries: Int,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.deadline", defaultValue = "PT15M")
    private val deadline: Duration,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.lease", defaultValue = "PT5M")
    private val lease: Duration,
    /** How many business days old the value date of a message may be when it goes on after a hold. */
    @ConfigProperty(
        name = "openbank.swift.debtor-standing-retry.value-date-past-tolerance-business-days",
        defaultValue = "1",
    )
    private val valueDateTolerance: Int,
) {
    /** Until then a check that is running keeps the message to itself. */
    fun leaseUntil(now: Instant): Instant = now.plus(lease)

    val longestDelay: Duration get() = max

    fun toBackoff() = RedriveBackoff(base, max, maxRetries)

    /**
     * No further check is allowed: the attempts are used up, the sweep was stopped for too long, or the
     * message waited for a person until its value date was too old. The deadline runs from the moment the
     * message was created or a person let it go on.
     */
    fun isOver(attempt: Int, message: SwiftMessage, now: Instant): Boolean {
        val resumedAt = message.releaseWindowStartedAt
        if (attempt > maxRetries || now.isAfter((resumedAt ?: message.createdAt).plus(deadline))) return true
        if (resumedAt == null) return false
        // The calendar of the payment currency. Currencies without one of their own only skip weekends.
        val calendar = BusinessCalendar.forCurrency(message.currency)
        var oldest = LocalDate.ofInstant(now, ZoneOffset.UTC)
        repeat(valueDateTolerance) { oldest = calendar.previousBusinessDay(oldest) }
        val valueDate = runCatching { LocalDate.parse(message.valueDate, DateTimeFormatter.BASIC_ISO_DATE) }
        return valueDate.getOrNull()?.isBefore(oldest) ?: true
    }
}
