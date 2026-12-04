// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentRequest
import com.openbank.delegation.application.port.out.ProposalFraudMetrics
import com.openbank.delegation.domain.model.FraudVerdictMode
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.delegation.domain.model.ProposalFraudEvidence.UnavailableCause
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * ADR-0384 D5 at the approval step. Two responsibilities, kept in one class so both fail-safes are
 * tested together:
 *
 * 1. [evidenceFor] obtains fraud-service's verdict within [timeout] and NEVER throws for a
 *    fraud-side failure: a timeout, transport error, error status or unreadable answer becomes
 *    [ProposalFraudEvidence.Unavailable] (`verdict_unavailable`). Caller cancellation is NOT a
 *    fraud failure and is rethrown.
 * 2. [decide] says whether approval may proceed. In [FraudVerdictMode.SHADOW] it always proceeds,
 *    whatever the verdict and whether or not one was obtained — a fraud outage must not block a
 *    customer, and a shadow DECLINE must not either.
 *
 * [FraudVerdictMode.ENFORCE] is refused at startup: enforcing needs the customer-facing friction
 * (CHALLENGE), the hold path (REVIEW -> ADR-0374 HELD) and a fail-closed decision for
 * `verdict_unavailable`, none of which exist yet. `@Startup` so the refusal fires at boot, not on
 * the first approval (an `@ApplicationScoped` bean is lazy).
 */
@Startup
@ApplicationScoped
class ProposalFraudGate @Inject constructor(
    private val port: ProposalFraudAssessmentPort,
    private val metrics: ProposalFraudMetrics,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.fraud.mode", defaultValue = "SHADOW")
    private val mode: FraudVerdictMode,
    @ConfigProperty(name = "openbank.delegation.payment-proposals.fraud.timeout", defaultValue = "PT0.8S")
    private val timeout: Duration,
) {
    init {
        requireSupported(mode)
        requireBounded(timeout)
    }

    suspend fun evidenceFor(request: ProposalFraudAssessmentRequest): ProposalFraudEvidence =
        evidenceFor(request.proposalId) { request }

    /**
     * [request] is built inside the guarded block, so a failure assembling it (a grant lookup, say)
     * is `verdict_unavailable` too, never an approval failure.
     */
    suspend fun evidenceFor(
        proposalId: UUID,
        request: suspend () -> ProposalFraudAssessmentRequest,
    ): ProposalFraudEvidence {
        val evidence = try {
            val answer = withTimeout(timeout.toMillis()) { port.assess(request()) }
            if (answer.verdict in ProposalFraudEvidence.VERDICTS) {
                runCatching {
                    ProposalFraudEvidence.Assessed(mode, answer.verdict, answer.modelVersion, answer.reasons)
                }
                    .getOrElse { ProposalFraudEvidence.Unavailable(mode, UnavailableCause.MALFORMED_RESPONSE) }
            } else {
                ProposalFraudEvidence.Unavailable(mode, UnavailableCause.MALFORMED_RESPONSE)
            }
        } catch (@Suppress("SwallowedException") e: TimeoutCancellationException) {
            // The timeout IS the outcome: it is recorded as TIMEOUT evidence, nothing is lost.
            ProposalFraudEvidence.Unavailable(mode, UnavailableCause.TIMEOUT)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            // Throwable, not Exception: a linkage or serialisation Error in the client must not
            // escape into the approval either. The cause class only, never the message (it can
            // echo request data).
            LOG.warnf("fraud assessment unavailable for proposal %s: %s", proposalId, e.javaClass.simpleName)
            ProposalFraudEvidence.Unavailable(mode, UnavailableCause.ERROR)
        }
        metrics.record(mode.name.lowercase(), outcomeOf(evidence))
        return evidence
    }

    /** True when approval may proceed. SHADOW: always. */
    @Suppress("UNUSED_PARAMETER") // the verdict is read by ENFORCE, which is not reachable yet
    fun decide(evidence: ProposalFraudEvidence): Boolean = when (mode) {
        FraudVerdictMode.SHADOW -> true
        FraudVerdictMode.ENFORCE -> error("ENFORCE is refused at construction and cannot be reached")
    }

    companion object {
        private val LOG: Logger = Logger.getLogger(ProposalFraudGate::class.java)
        val MAX_TIMEOUT: Duration = Duration.ofSeconds(2)

        fun outcomeOf(evidence: ProposalFraudEvidence): String = when (evidence) {
            is ProposalFraudEvidence.Assessed -> evidence.verdict.lowercase()
            is ProposalFraudEvidence.Unavailable -> "unavailable_" + evidence.cause.name.lowercase()
        }

        private fun requireSupported(mode: FraudVerdictMode) {
            require(mode == FraudVerdictMode.SHADOW) {
                "openbank.delegation.payment-proposals.fraud.mode=$mode is not supported yet: only SHADOW " +
                    "(ADR-0384 D5; enforcement needs CHALLENGE friction, the REVIEW hold and a fail-closed " +
                    "verdict_unavailable decision first)"
            }
        }

        private fun requireBounded(timeout: Duration) {
            require(!timeout.isNegative && !timeout.isZero && timeout <= MAX_TIMEOUT) {
                "fraud timeout must be within (0, $MAX_TIMEOUT]: the approval waits for it"
            }
        }
    }
}
