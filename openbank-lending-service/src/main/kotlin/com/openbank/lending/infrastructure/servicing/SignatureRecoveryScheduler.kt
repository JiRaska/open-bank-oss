// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.out.FosLoanOperations
import com.openbank.lending.application.port.out.FosOperation
import com.openbank.lending.application.port.out.SignatureIntent
import com.openbank.lending.application.port.out.SignatureIntents
import com.openbank.lending.application.usecase.LendingService
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.observability.DomainMetrics
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Duration

@Startup
@ApplicationScoped
class SignatureRecoveryScheduler(
    private val intents: SignatureIntents,
    private val fos: FosLoanOperations,
    private val lending: LendingService,
    metrics: DomainMetrics,
) {
    private val liveness = metrics.registerWorkflowLiveness("lending-signature-recovery", Duration.ofMinutes(1))

    @Scheduled(
        identity = "lending-signature-recovery",
        every = "{lending.origination.signature-recovery-interval:10s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    // The scheduler boundary records an escaping failure before rethrowing it.
    @Suppress("TooGenericExceptionCaught")
    suspend fun recover() {
        var succeeded = 0
        var signatureFailed = 0
        var fosFailed = 0
        try {
            intents.claimDue(BATCH_SIZE).awaitSuspending().forEach { intent ->
                if (recoverSignature(intent)) succeeded++ else signatureFailed++
            }
            fos.claimDue(BATCH_SIZE).awaitSuspending().forEach { operation ->
                if (recoverFos(operation)) succeeded++ else fosFailed++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness.recordRun(
                succeeded,
                mapOf(
                    "recovery_aborted" to 1,
                    "signature_recovery_failed" to signatureFailed,
                    "fos_recovery_failed" to fosFailed,
                ),
            )
            throw failure
        }
        liveness.recordRun(
            succeeded = succeeded,
            failedByReason = mapOf(
                "signature_recovery_failed" to signatureFailed,
                "fos_recovery_failed" to fosFailed,
            ),
        )
    }

    private suspend fun recoverSignature(intent: SignatureIntent): Boolean =
        SyntheticTaintKafkaRail.withTaint(intent.synthetic) {
            lending.finishSignatureIntent(intent).replaceWith(true)
                .onFailure { failure -> failure is RuntimeException && failure !is CancellationException }
                .recoverWithItem { failure: Throwable ->
                    log.warnf(
                        "Signature recovery could not complete operation %s (%s)",
                        intent.id,
                        failure.javaClass.simpleName,
                    )
                    false
                }.awaitSuspending()
        }

    private suspend fun recoverFos(operation: FosOperation): Boolean =
        SyntheticTaintKafkaRail.withTaint(operation.command.synthetic) {
            lending.resumeFosOperation(operation).replaceWith(true)
                .onFailure { failure -> failure is RuntimeException && failure !is CancellationException }
                .recoverWithItem { failure: Throwable ->
                    log.warnf("FOS commitment recovery failed (%s)", failure.javaClass.simpleName)
                    false
                }.awaitSuspending()
        }

    private companion object {
        val log: Logger = Logger.getLogger(SignatureRecoveryScheduler::class.java)
        const val BATCH_SIZE = 20
    }
}
