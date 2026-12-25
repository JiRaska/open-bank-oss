// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.PendingRepayments
import com.openbank.lending.application.usecase.LoanRepaymentService
import com.openbank.lending.application.usecase.TerminationService
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Finishes repayments, settlements and withdrawals whose caller never came back (ADR-0264 phase D). A
 * PENDING repayment blocks its loan, and the borrower may already be debited, so it cannot wait for a person
 * to repeat the request. The same holds for an open settlement or withdrawal.
 *
 * It runs the same steps as the caller's retry, on the committed amounts and references. It decides
 * nothing: an outcome that is still unknown stays PENDING, and the next pass tries again.
 */
@Startup
@ApplicationScoped
class LoanRepaymentRecoveryScheduler(
    private val repayments: LoanRepaymentRepository,
    private val service: LoanRepaymentService,
    private val termination: TerminationService,
    private val clock: Clock,
    metrics: DomainMetrics,
    registry: MeterRegistry,
) {
    private val liveness = metrics.registerWorkflowLiveness("lending-repayment-recovery", Duration.ofMinutes(1))

    // Empty until the first pass, so a cold pod reads 0 and not an alarming age.
    @Volatile
    private var backlog = PendingRepayments(0, null)

    @Volatile
    private var openExits = PendingRepayments(0, null)

    init {
        // Literal names: the gate on alert metrics reads them from the source.
        Gauge.builder("openbank.lending.repayment.pending") { backlog.count.toDouble() }
            .description("Loan repayments whose outcome is not known yet").tag("service", SERVICE).register(registry)
        Gauge.builder("openbank.lending.repayment.pending.oldest.age.seconds") { backlog.oldestAge() }
            .description("Age of the oldest pending loan repayment").tag("service", SERVICE).register(registry)
        Gauge.builder("openbank.lending.exit.open") { openExits.count.toDouble() }
            .description("Loan settlements and withdrawals not finished yet").tag("service", SERVICE).register(registry)
        Gauge.builder("openbank.lending.exit.open.oldest.age.seconds") { openExits.oldestAge() }
            .description("Age of the oldest open settlement or withdrawal").tag("service", SERVICE).register(registry)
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
            .forEach { attempt("repayment ${it.id}", it.synthetic) { service.resume(it) } }
        repayments.claimExitsForRecovery(now, now.plus(LoanRepaymentRepository.RECOVERY_DELAY), BATCH_SIZE)
            .awaitSuspending()
            .forEach { attempt("${it.kind} of loan ${it.loanId.value}", it.synthetic) { termination.resume(it) } }
        backlog = repayments.pendingBacklog().awaitSuspending()
        openExits = repayments.openExitBacklog().awaitSuspending()
        liveness.recordSuccess()
    }

    private suspend fun attempt(what: String, synthetic: Boolean, work: () -> Uni<*>) =
        SyntheticTaintKafkaRail.withTaint(synthetic) {
            work().replaceWith(Unit)
                .onFailure { it is RuntimeException && it !is CancellationException }
                .recoverWithItem { failure: Throwable ->
                    log.warnf("%s not recovered (%s)", what, failure.javaClass.simpleName)
                    Unit
                }.awaitSuspending()
        }

    private fun PendingRepayments.oldestAge(): Double =
        oldestRequestedAt?.let { Duration.between(it.toInstant(), clock.instant()).seconds.toDouble() } ?: 0.0

    private companion object {
        val log: Logger = Logger.getLogger(LoanRepaymentRecoveryScheduler::class.java)
        const val BATCH_SIZE = 20
        const val SERVICE = "lending"
    }
}
