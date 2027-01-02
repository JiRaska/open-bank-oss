// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * How often one consent may ask about funds in 24 hours, and how often it may hear "no" to an ever smaller
 * amount. A value outside the ranges stops the start. `@Startup`, because a lazy bean would check nothing at boot.
 */
@Startup
@ApplicationScoped
class FundsCheckLimits(
    @ConfigProperty(name = "openbank.psd2.funds-confirmation.max-questions", defaultValue = "30")
    val questions: Int,
    @ConfigProperty(name = "openbank.psd2.funds-confirmation.max-narrowing-refusals", defaultValue = "3")
    val narrowingRefusals: Int,
) {
    init {
        require(questions in 1..MAX_QUESTIONS) { "max-questions must be 1 to $MAX_QUESTIONS, is $questions" }
        require(narrowingRefusals in 1..MAX_NARROWING_REFUSALS) {
            "max-narrowing-refusals must be 1 to $MAX_NARROWING_REFUSALS, is $narrowingRefusals"
        }
    }

    private companion object {
        /** Above these the limits would no longer slow a search down. */
        const val MAX_QUESTIONS = 100
        const val MAX_NARROWING_REFUSALS = 10
    }
}
