// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.PendingRepayments
import com.openbank.lending.application.usecase.LoanRepaymentService
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Finishes repayments whose caller never came back (ADR-0264 phase D). A PENDING repayment blocks its
 * loan, and the borrower may already be debited, so it cannot wait for a person to repeat the request.
 *
 * It runs the same steps as the caller's retry, on the committed split and references. It decides
 * nothing: an outcome that is still unknown stays PENDING, and the next pass tries again.
 */
@Startup
@ApplicationScoped
class LoanRepaymentRecoveryScheduler(
    private val repayments: LoanRepaymentRepository,
    private val service: LoanRepaymentService,
    private val clock: Clock,
    metrics: DomainMetrics,
    registry: MeterRegistry,
) {
    private val liveness = metrics.registerWorkflowLiveness("lending-repayment-recovery", Duration.ofMinutes(1))

    // Empty until the first pass, so a cold pod reads 0 and not an alarming age.
    @Volatile
    private var backlog = PendingRepayments(0, null)

    init {
        Gauge.builder("openbank.lending.repayment.pending") { backlog.count.toDouble() }
            .description("Loan repayments whose outcome is not known yet")
            .tag("service", SERVICE).register(registry)
        Gauge.builder("openbank.lending.repayment.pending.oldest.age.seconds") {
            backlog.oldestRequestedAt?.let { Duration.between(it.toInstant(), clock.instant()).seconds.toDouble() }
                ?: 0.0
        }.description("Age of the oldest loan repayment whose outcome is not known yet")
            .tag("service", SERVICE).register(registry)
    }

    @Scheduled(
        identity = "lending-repayment-recovery",
        every = "{lending.repayment.recovery-interval:60s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun recover() {
        val now = OffsetDateTime.now(clock)
        repayments.claimForRecovery(now, now.plus(LoanRepaymentRepository.RECOVERY_DELAY), BATCH_SIZE)
            .awaitSuspending()
            .forEach { repayment ->
                SyntheticTaintKafkaRail.withTaint(repayment.synthetic) {
                    service.resume(repayment).replaceWith(Unit)
                        .onFailure { it is RuntimeException && it !is CancellationException }
                        .recoverWithItem { failure: Throwable ->
                            log.warnf("repayment %s not recovered (%s)", repayment.id, failure.javaClass.simpleName)
                            Unit
                        }.awaitSuspending()
                }
            }
        backlog = repayments.pendingBacklog().awaitSuspending()
        liveness.recordSuccess()
    }

    private companion object {
        val log: Logger = Logger.getLogger(LoanRepaymentRecoveryScheduler::class.java)
        const val BATCH_SIZE = 20
        const val SERVICE = "lending"
    }
}
