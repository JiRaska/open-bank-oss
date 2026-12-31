// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.infrastructure.observability.DebtorStandingMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

class DebtorStandingCheckTest {

    @Test
    fun `an answer is taken at once and reads the debtor account`(): Unit = runBlocking {
        for (mayDebit in listOf(true, false)) {
            val expected = AccountStandingLookup.Known(mayDebit)
            val answers = StandingAnswers { accountId ->
                assertThat(accountId).isEqualTo(PAYMENT.debtorAccountId)
                AccountStandingLookup.Known(mayDebit)
            }

            assertThat(answers.check().check(PAYMENT)).isEqualTo(expected)
            assertThat(answers.lookups).isEqualTo(1)
            assertThat(answers.outcomes).containsExactly(expected)
        }
    }

    @Test
    fun `a missing answer is unavailable and is asked for only once per attempt`(): Unit = runBlocking {
        val noAnswer = AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)
        val answers = StandingAnswers { noAnswer }

        assertThat(answers.check().check(PAYMENT)).isEqualTo(noAnswer)
        assertThat(answers.lookups).isEqualTo(1)
        assertThat(answers.outcomes).containsExactly(noAnswer)
    }

    @Test
    fun `a cancelled check is cancelled and gives no outcome`() {
        val answers = StandingAnswers { throw CancellationException("stopping") }

        assertThatThrownBy { runBlocking { answers.check().check(PAYMENT) } }
            .isInstanceOf(CancellationException::class.java)
        assertThat(answers.outcomes).isEmpty()
    }

    @Test
    fun `every outcome is a series from the start and carries only the rail and the outcome`() {
        val registry = SimpleMeterRegistry()
        val metrics = DebtorStandingMetrics().also { it.bindTo(registry) }
        val atStart = registry.find(DebtorStandingMetrics.METRIC).counters().map { it.count() }
        assertThat(atStart).containsExactly(0.0, 0.0, 0.0)

        metrics.record(AccountStandingLookup.Known(mayDebit = true))
        repeat(2) { metrics.record(AccountStandingLookup.Known(mayDebit = false)) }
        repeat(3) { metrics.record(AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)) }

        metrics.recordGivenUp()
        assertThat(registry.counter(DebtorStandingMetrics.GIVEN_UP_METRIC, "rail", "SEPA").count()).isEqualTo(1.0)
        val counters = registry.find(DebtorStandingMetrics.METRIC).counters()
        assertThat(counters.associate { it.id.getTag("outcome") to it.count() })
            .isEqualTo(mapOf("may_debit" to 1.0, "may_not_debit" to 2.0, "unavailable" to 3.0))
        assertThat(counters.flatMap { c -> c.id.tags.map { it.key } }.toSet())
            .containsExactlyInAnyOrder("rail", "outcome")
    }

    private companion object {
        val PAYMENT = SepaPayment(
            id = UUID.randomUUID(), idempotencyKey = "standing", type = SepaPaymentType.SCT,
            status = SepaPaymentStatus.VALIDATED, debtorAccountId = UUID.randomUUID(),
            debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
            creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
            creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
            remittanceInfo = null, endToEndId = "standing", rejectReason = null, rejectDetail = null,
            submittedAt = null, completedAt = null, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
        )
    }
}
