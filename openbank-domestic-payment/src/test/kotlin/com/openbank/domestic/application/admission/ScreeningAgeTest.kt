// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.admission

import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.FraudScoreOutcome
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.fincrime.admission.AdmissionDecision
import com.openbank.libs.fincrime.admission.AdmissionResult
import com.openbank.libs.fincrime.admission.AdmissionStep
import com.openbank.libs.fincrime.admission.StepOutcome
import com.openbank.libs.fincrime.admission.UnavailableCause
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** How old the screening that decides a payment may be, across repeated attempts of one evaluation. */
class ScreeningAgeTest {
    private val start = Instant.parse("2027-01-01T00:00:00Z")
    private var now = start
    private var saysWhen = true

    /** As sanctions-service: a known key is answered with the screening stored for it. */
    private val stored = linkedMapOf<String, ScreenedName>()
    private val screening = object : SanctionsScreeningPort {
        override suspend fun screen(name: String, role: ScreeningRole, idempotencyKey: String) =
            stored.getOrPut(idempotencyKey) {
                ScreenedName(
                    ScreeningResult(name, role, ScreeningMatchStatus.CLEAR, 0.0, null),
                    truncated = false,
                    checkedAt = now.takeIf { saysWhen },
                )
            }
    }
    private val standing = mockk<AccountStandingPort> {
        coEvery { debtorStanding(any()) } returns AccountStandingLookup.Known(UUID.randomUUID(), true, null)
    }
    private val fraud = mockk<FraudScoringPort> {
        coEvery { score(any()) } returns FraudScoreOutcome(FraudVerdict.ALLOW, 1, "r", emptyList())
    }
    private val clock = mockk<Clock> { every { instant() } answers { now } }
    private val chain = DomesticAdmissionChain(
        standing,
        screening,
        fraud,
        mockk(relaxed = true),
        mockk(relaxed = true),
        true,
        Duration.ofSeconds(30),
        clock,
    )
    private val payment = mockk<DomesticPayment>(relaxed = true) {
        every { id } returns UUID.randomUUID()
        every { debtorName } returns "Debtor Name"
        every { creditorName } returns "Creditor Name"
        every { amount } returns Money.of(BigDecimal("20.00"), "CZK")
        every { transferScope } returns DomesticTransferScope.EXTERNAL
        every { admissionFraudScore } returns null
    }

    /** One attempt of the same evaluation, [after] its start. */
    private fun attempt(after: Duration): AdmissionResult = runBlocking {
        now = start.plus(after)
        chain.admit(payment, "evaluation-1") {}
    }

    @Test
    fun `an attempt within the limit makes no second screening and one after it makes exactly one`() {
        val limit = DomesticAdmissionChain.SCREENING_MAX_AGE
        attempt(Duration.ZERO)
        assertThat(stored).hasSize(BOTH_NAMES)

        attempt(limit.minusSeconds(1))
        assertThat(stored).describedAs("within the limit").hasSize(BOTH_NAMES)

        // At the limit both names are screened once more, and later attempts of that period share it.
        for (after in listOf(limit, limit.plusHours(1), limit.multipliedBy(2).minusSeconds(1))) {
            assertThat(attempt(after).decision).isEqualTo(AdmissionDecision.ALLOW)
            assertThat(stored).describedAs("after %s", after).hasSize(2 * BOTH_NAMES)
        }

        attempt(limit.multipliedBy(2))
        assertThat(stored).describedAs("one more period").hasSize(3 * BOTH_NAMES)
    }

    @Test
    fun `a screening that does not say when it was made does not decide the payment`() {
        saysWhen = false

        val result = attempt(Duration.ZERO)

        assertThat(result.decision).isEqualTo(AdmissionDecision.HOLD)
        assertThat(result[AdmissionStep.SANCTIONS].outcome)
            .isEqualTo(StepOutcome.Unavailable(UnavailableCause.MISSING_DATA))
    }

    private companion object {
        const val BOTH_NAMES = 2
    }
}
