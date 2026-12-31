// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty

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
     * Null when the instruction may be created, otherwise the refusal to return. While the switch is
     * off nothing is refused and no challenge is spent; the count says what the switch would do. A
     * challenge that is present is counted apart, because checking it would spend it.
     */
    internal fun refusal(operation: String, scaChallengeId: String?, gate: () -> Response?): Response? {
        if (!enforce) {
            count(operation, if (ScaConsume.challengeId(scaChallengeId) == null) WOULD_REFUSE else NOT_CHECKED)
            return null
        }
        val refused = gate()
        count(operation, if (refused == null) AUTHORISED else REFUSED)
        return refused
    }

    private fun count(operation: String, outcome: String) =
        meters.counter(METRIC, "operation", operation, "outcome", outcome).increment()

    internal companion object {
        const val METRIC = "openbank.edge.recurring.sca"
        const val AUTHORISED = "authorised"
        const val REFUSED = "refused"
        const val WOULD_REFUSE = "would_refuse"
        const val NOT_CHECKED = "challenge_not_checked"
    }
}
