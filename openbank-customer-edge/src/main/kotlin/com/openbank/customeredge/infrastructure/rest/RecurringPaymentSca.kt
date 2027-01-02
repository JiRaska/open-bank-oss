// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty

internal sealed interface RecurringScaDecision {
    data class Refused(val response: Response) : RecurringScaDecision

    /** Create it. [evidence] is what the audit trail keeps: the spent challenge or the exemption. */
    data class Create(val evidence: Map<String, String?> = emptyMap()) : RecurringScaDecision
}

/**
 * Strong customer authentication for a recurring instruction that is created directly (#15759): a
 * standing order or a direct-debit mandate of a personal customer, or of a company whose signing
 * policy asks for one signature. An instruction held for co-signatures never gets here: its hold
 * has already spent the initiator's challenge.
 *
 * The check itself is the payment routes' settlement gate, passed in as `gate`, so there is one
 * implementation of "verify and spend". This class owns the switch and the count.
 */
@ApplicationScoped
class RecurringPaymentSca(
    private val meters: MeterRegistry,
    /** No Kotlin default: it would make Arc ignore the configuration (see [EdgeFeatures]). */
    @ConfigProperty(name = "openbank.edge.recurring-sca.enforce", defaultValue = "false")
    private val enforce: Boolean,
) {

    internal fun enforced(): Boolean = enforce

    /**
     * [ownAccount] says whether the bank itself has confirmed that the money stays with the customer;
     * such an instruction is exempt, as a transfer between own accounts is (RTS 2018/389 Art. 15).
     *
     * While the switch is off nothing is refused and no challenge is spent; the count says what the
     * switch would do. A challenge that is present is counted apart, because checking it would spend it.
     */
    internal fun decide(
        operation: String,
        scaChallengeId: String?,
        ownAccount: () -> Boolean,
        gate: () -> Response?,
    ): RecurringScaDecision {
        val challenge = ScaConsume.challengeId(scaChallengeId)
        if (!enforce) {
            count(
                operation,
                when {
                    challenge != null -> NOT_CHECKED
                    ownAccount() -> EXEMPT
                    else -> WOULD_REFUSE
                },
            )
            return RecurringScaDecision.Create()
        }
        if (ownAccount()) {
            count(operation, EXEMPT)
            return RecurringScaDecision.Create(
                mapOf("scaExemption" to CustomerEdgeResource.SCA_EXEMPTION_OWN_ACCOUNT),
            )
        }
        gate()?.let {
            count(operation, REFUSED)
            return RecurringScaDecision.Refused(it)
        }
        count(operation, AUTHORISED)
        return RecurringScaDecision.Create(mapOf("scaChallengeId" to challenge.toString()))
    }

    private fun count(operation: String, outcome: String) =
        meters.counter(METRIC, "operation", operation, "outcome", outcome).increment()

    internal companion object {
        const val METRIC = "openbank.edge.recurring.sca"
        const val AUTHORISED = "authorised"
        const val EXEMPT = "exempt"
        const val REFUSED = "refused"
        const val WOULD_REFUSE = "would_refuse"
        const val NOT_CHECKED = "challenge_not_checked"
    }
}
