// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.usecase

import com.openbank.fraud.application.port.out.AccountPartyLookupPort
import com.openbank.fraud.application.port.out.FraudHoldRepository
import com.openbank.fraud.application.port.out.FraudScoreRepository
import com.openbank.fraud.domain.model.FraudVerdict
import com.openbank.fraud.infrastructure.persistence.FraudOutboxRepositoryImpl
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * ADR-0220 D3.5's fraud-hold signal (issue #2749) — deliberately conservative and
 * marketing-suppression-only, per the design decision recorded on the issue: triggers on
 * repeated REVIEW (no rule in `FraudRuleEngine` produces DECLINE today, and adding one would
 * change real scoring behaviour, which this signal must never do), and auto-expires rather than
 * needing a manual clear (there is no fraud-case/investigation lifecycle in this service to
 * resolve one from). This NEVER touches account/payment restrictions — those stay the entirely
 * separate, manual, `ROLE_OPERATOR`-gated account-service freeze.
 *
 * Called from [FraudScoringService.score] in the same fire-and-forget, exceptions-swallowed slot
 * as `runShadow` — a hold-raising failure must never affect the returned
 * [com.openbank.fraud.domain.model.FraudScore] or slow the money-path scoring call.
 */
@ApplicationScoped
class FraudHoldService @Inject constructor(
    private val scoreRepo: FraudScoreRepository,
    private val holdRepo: FraudHoldRepository,
    private val accountClient: AccountPartyLookupPort,
    private val outbox: FraudOutboxRepositoryImpl,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.fraud-hold.review-threshold", defaultValue = "3")
    private val reviewThreshold: Int,
    @ConfigProperty(name = "openbank.fraud-hold.window-days", defaultValue = "30")
    private val windowDays: Long,
    @ConfigProperty(name = "openbank.fraud-hold.ttl-days", defaultValue = "30")
    private val ttlDays: Long,
) {
    /**
     * Field-injected rather than a constructor parameter: the constructor already takes 8,
     * and detekt's LongParameterList fires AT `constructorThreshold: 9`, not above it.
     */
    @Inject
    lateinit var domainMetrics: DomainMetrics

    private var liveness: WorkflowLivenessRecorder? = null

    /**
     * Registered on StartupEvent, not @PostConstruct: @ApplicationScoped is LAZY, so a
     * @PostConstruct would first run when the cron first fires and the gauge would be ABSENT until
     * then — and absent is a different signal from stale.
     */
    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    private val log = Logger.getLogger(FraudHoldService::class.java)

    /**
     * Checked after every scoring decision, but only ever acts on REVIEW — ALLOW/CHALLENGE/DECLINE
     * carry no repeated-review signal to count. Side-effect only: never returns anything the
     * caller's response depends on.
     */
    @Suppress("TooGenericExceptionCaught") // same fail-open contract as runShadow — never breaks scoring
    suspend fun maybeRaise(accountId: UUID?, verdict: FraudVerdict) {
        if (verdict != FraudVerdict.REVIEW || accountId == null) return
        try {
            val since = Instant.now(clock).minus(Duration.ofDays(windowDays))
            val recentReviews = scoreRepo.countRecentByAccountAndVerdict(accountId, FraudVerdict.REVIEW.name, since)
            if (recentReviews < reviewThreshold) return

            val partyId = accountClient.findPartyByAccountId(accountId) ?: return
            val now = Instant.now(clock)
            Panache.withTransaction {
                holdRepo.raise(
                    partyId = partyId,
                    accountId = accountId,
                    reason = REASON_REPEATED_REVIEW,
                    ruleVersion = RULE_VERSION,
                    setAt = now,
                    expiresAt = now.plus(Duration.ofDays(ttlDays)),
                ).chain { _: Void? ->
                    emitHoldChanged(partyId, accountId, active = true, reason = REASON_REPEATED_REVIEW, now)
                }
            }.awaitSuspending()
            log.infof(
                "fraud-hold raised party=%s account=%s reviews_in_window=%d threshold=%d",
                partyId,
                accountId,
                recentReviews,
                reviewThreshold,
            )
        } catch (ex: Exception) {
            log.warnf(ex, "fraud-hold check failed for account %s (scoring unaffected)", accountId)
        }
    }

    /**
     * Clears every hold whose TTL has passed. Scheduled rather than reactive to a "good behaviour"
     * signal — this service has no positive event (an account simply not re-entering REVIEW is not
     * observable as a discrete moment) to clear on, matching the auto-expiry design decision.
     */
    @Scheduled(
        every = "\${openbank.fraud-hold.sweep-interval:1h}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "fraud-hold-expiry-sweep",
    )
    @Suppress("TooGenericExceptionCaught")
    suspend fun sweepExpired() {
        var committed = 0
        try {
            val now = Instant.now(clock)
            for (record in holdRepo.findExpiredActive(now)) {
                val cleared = Panache.withTransaction {
                    holdRepo.clearExpired(record.partyId, record.expiresAt, now)
                        .chain { updated ->
                            if (updated) {
                                emitHoldChanged(record.partyId, record.accountId, active = false, REASON_EXPIRED, now)
                                    .replaceWith(true)
                            } else {
                                Uni.createFrom().item(false)
                            }
                        }
                }.awaitSuspending()
                if (cleared) committed++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(succeeded = committed, failedByReason = mapOf("expiry_failed" to 1))
            log.warnf(failure, "fraud-hold expiry sweep failed")
            return
        }
        liveness?.recordRun(succeeded = committed)
        if (committed > 0) {
            log.infof("fraud-hold expiry sweep cleared=%d", committed)
        }
    }

    private fun emitHoldChanged(
        partyId: UUID,
        accountId: UUID,
        active: Boolean,
        reason: String,
        occurredAt: Instant,
    ): Uni<Void> {
        val payload = """{"partyId":"$partyId","accountId":"$accountId","active":$active,""" +
            """"reason":"$reason","ruleVersion":"$RULE_VERSION","occurredAt":"$occurredAt"}"""
        return outbox.persistInTransaction(
            OutboxMessage(
                eventId = Ids.newId(),
                aggregateId = partyId,
                eventType = "fraud.hold_changed",
                payload = payload,
                createdAt = occurredAt,
            ),
        ).replaceWithVoid()
    }

    private companion object {
        const val WORKFLOW_NAME = "fraud-hold-expiry-sweep"

        /**
         * Matches the @Scheduled default `openbank.fraud-hold.sweep-interval:1h`. The
         * staleness rule bakes in a 2x multiplier, so this is the SCHEDULE, not a tighter
         * SLA — and a deployment that widens the cron without widening this makes the
         * gauge over-strict rather than lax, which is the safe direction to be wrong in.
         */
        val EXPECTED_INTERVAL: Duration = Duration.ofHours(1)

        const val RULE_VERSION = "fraud-hold-v1"
        const val REASON_REPEATED_REVIEW = "repeated_review"
        const val REASON_EXPIRED = "expired"
    }
}
