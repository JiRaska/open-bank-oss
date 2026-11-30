// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain

import com.openbank.lending.domain.model.BorrowerDistressSignals
import com.openbank.lending.domain.model.CourtRegisterSignalState
import com.openbank.lending.domain.model.CreditOfferDecision
import com.openbank.lending.domain.model.CreditOfferEligibility
import com.openbank.lending.domain.model.CreditOfferPolicy
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant

class CreditOfferPolicyEvidenceTest {
    @Test
    fun `policy accepts zero optional windows but rejects every negative threshold`() {
        val zeroWindows = CreditOfferPolicy(
            version = 1,
            minimumBufferDays = 0,
            affordabilityCoolingDays = 0,
            contactFrequencyDays = 0,
            minimumMonthsObserved = 0,
        )
        val custom = CreditOfferPolicy(7, 21, 14, 30, 6)

        assertThat(zeroWindows.minimumBufferDays).isZero()
        assertThat(custom.version).isEqualTo(7)
        assertThat(custom.minimumBufferDays).isEqualTo(21)
        assertThat(custom.affordabilityCoolingDays).isEqualTo(14)
        assertThat(custom.contactFrequencyDays).isEqualTo(30)
        assertThat(custom.minimumMonthsObserved).isEqualTo(6)
        assertThatThrownBy { custom.copy(version = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { custom.copy(minimumBufferDays = -1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { custom.copy(affordabilityCoolingDays = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { custom.copy(contactFrequencyDays = -1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { custom.copy(minimumMonthsObserved = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `history exactly at the configured minimum is sufficient evidence`() {
        val policy = CreditOfferPolicy.V1
        val signals = BorrowerDistressSignals(
            hasArrears = false,
            hasNegativeBalance = false,
            enforcementSignal = CourtRegisterSignalState.CLEAR,
            insolvencySignal = CourtRegisterSignalState.CLEAR,
            inHardshipArrangement = false,
            lastAffordabilityFailureAt = null,
            bufferDays = policy.minimumBufferDays,
            monthsObserved = policy.minimumMonthsObserved,
            lastCreditContactAt = null,
            inputsChangedSinceLastContact = true,
            complete = true,
        )

        val decision = CreditOfferEligibility.evaluate(true, signals, Instant.parse("2026-11-30T12:00:00Z"), policy)

        assertThat(decision).isEqualTo(CreditOfferDecision.Allowed(policy.version))
        assertThat(decision.policyVersion).isEqualTo(1)
    }
}
