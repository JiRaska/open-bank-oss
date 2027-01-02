// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.AccountDirectoryPort
import com.openbank.interest.application.port.out.AccountPage
import com.openbank.interest.application.port.out.AccountSnapshot
import com.openbank.interest.application.port.out.BalanceSnapshot
import com.openbank.interest.application.port.out.CapitalizationPosting
import com.openbank.interest.application.port.out.InterestAccrualRepository
import com.openbank.interest.application.port.out.InterestAccrualTransaction
import com.openbank.interest.application.port.out.InterestCapitalizationRepository
import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.port.out.InterestRateConfigRepository
import com.openbank.interest.application.port.out.LedgerPostingPort
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.application.port.out.TaxProfilePort
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.AccrualStatus
import com.openbank.interest.domain.model.DayCount
import com.openbank.interest.domain.model.InterestAccrual
import com.openbank.interest.domain.model.InterestCapitalization
import com.openbank.interest.domain.model.InterestRateConfig
import com.openbank.interest.domain.model.InterestRateType
import com.openbank.interest.domain.tax.TaxProfile
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * `InterestService` under `decision-mode: ir` (ADR-0352 §9): the amounts come from the injected
 * [InterestIrDecisionPort]; a refusal is never answered by the legacy arithmetic and posts nothing; a
 * deterministic refusal is counted apart and does not make the run incomplete; a retried claim replays the
 * gross frozen with it instead of asking the IR again.
 */
class InterestServiceIrDecisionTest {

    private val clock = Clock.fixed(Instant.parse("2026-01-21T00:00:00Z"), ZoneOffset.UTC)
    private val configRepo = mockk<InterestRateConfigRepository>()
    private val accrualRepo = mockk<InterestAccrualRepository>()
    private val capitalizationRepo = mockk<InterestCapitalizationRepository>()
    private val taxProfilePort = mockk<TaxProfilePort>()
    private val ledgerPostingPort = mockk<LedgerPostingPort>()
    private val accountDirectoryPort = mockk<AccountDirectoryPort>()
    private val transactions = mockk<InterestAccrualTransaction>().also { t ->
        every { t.withAccrual(any()) } answers { firstArg<() -> Uni<InterestAccrual>>().invoke() }
    }

    /** A scripted IR: each call answers what the test set, and every call is counted. */
    private class StubIr : InterestIrDecisionPort {
        var accrual: () -> BigDecimal? = { null }
        var gross: () -> BigDecimal? = { null }
        var grossCalls = 0
        var lastConfigIds: Set<UUID>? = null

        override fun accrualAmount(request: AccrualRequest, configId: UUID): Uni<BigDecimal?> =
            Uni.createFrom().item { accrual() }

        override fun capitalisationGross(
            accountId: UUID,
            productId: String,
            currency: String,
            periodTo: LocalDate,
            totalAccrued: BigDecimal,
            configIds: Set<UUID>,
        ): Uni<BigDecimal?> {
            grossCalls++
            lastConfigIds = configIds
            return Uni.createFrom().item { gross() }
        }
    }

    private val ir = StubIr()
    private val service = InterestService(
        configRepo,
        accrualRepo,
        capitalizationRepo,
        taxProfilePort,
        ledgerPostingPort,
        accountDirectoryPort,
        "ACT_365",
        "SAVINGS",
        clock,
    ).also {
        it.accrualTransactions = transactions
        it.irDecision = ir
    }

    private val accountId = UUID.fromString("21212121-2121-2121-2121-212121212121")
    private val date = LocalDate.of(2026, 1, 20)
    private val config = InterestRateConfig(
        id = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
        productId = "SAVINGS",
        currency = "CZK",
        rateType = InterestRateType.FIXED,
        annualRate = BigDecimal("0.0365"),
        minBalance = BigDecimal.ZERO,
        maxBalance = BigDecimal("1000000.00"),
        dayCount = DayCount.ACT_365,
        effectiveFrom = LocalDate.of(2026, 1, 1),
        effectiveTo = null,
        active = true,
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        updatedAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )
    private val saved: CapturingSlot<InterestAccrual> = slot()
    private val claimedGross: CapturingSlot<BigDecimal> = slot()
    private val posting: CapturingSlot<CapitalizationPosting> = slot()

    private fun stubAccrualWorld() {
        every { accrualRepo.findByNaturalKey(any(), any(), any(), any()) } returns Uni.createFrom().nullItem()
        every { configRepo.findEffectiveRate(accountId, "SAVINGS", date, "CZK") } returns Uni.createFrom().item(config)
        every { accrualRepo.save(capture(saved)) } answers { Uni.createFrom().item(firstArg<InterestAccrual>()) }
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(listOf(AccountSnapshot(accountId, "SAVINGS", "SAVINGS", "CZK")), nextCursor = null),
        )
        every { accountDirectoryPort.bookedBalance(accountId) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("100000.00"), "CZK"))
    }

    private fun stubCapitalizationWorld() {
        every { accrualRepo.findOutstandingCapitalizationClaims() } returns Uni.createFrom().item(emptyList())
        every { accrualRepo.findClaimedForCapitalization(any(), any()) } returns Uni.createFrom().item(emptyList())
        every { accrualRepo.claimForCapitalization(any(), any(), any(), capture(claimedGross), any()) } returns
            Uni.createFrom().item(Unit)
        every { taxProfilePort.resolve(any()) } returns Uni.createFrom().item(TaxProfile.FAIL_SAFE_DEFAULT)
        every { ledgerPostingPort.postWithReceipt(capture(posting)) } returns Uni.createFrom().nullItem()
        every { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) } answers
            { Uni.createFrom().item(firstArg<InterestCapitalization>()) }
    }

    private fun accrual(amount: String, configId: UUID = config.id) = InterestAccrual(
        accountId = accountId,
        productId = "SAVINGS",
        configId = configId,
        accrualDate = LocalDate.of(2026, 1, 18),
        balance = BigDecimal("100000.00"),
        dailyRate = BigDecimal("0.0001000000"),
        accruedAmount = BigDecimal(amount),
        currency = "CZK",
        createdAt = OffsetDateTime.parse("2026-01-18T00:00:00Z"),
    )

    @Test
    fun `the IR's accrual amount is the one saved, beside the config's informational daily rate`() {
        stubAccrualWorld()
        ir.accrual = { BigDecimal("9.876543") }

        service.accrue(AccrualRequest(accountId, "SAVINGS", BigDecimal("100000.00"), "CZK", date))
            .await().indefinitely()

        assertThat(saved.captured.accruedAmount).isEqualByComparingTo("9.876543")
        // legacy would have been 100000 x 0.0365 / 365 = 10.000000: the IR, not the arithmetic, decided.
        assertThat(saved.captured.dailyRate).isEqualByComparingTo("0.0001000000")
    }

    @Test
    fun `a transient refusal saves no accrual and fails the account, so the day is held`() {
        stubAccrualWorld()
        ir.accrual = { throw ProductIrDecisionRefusedException("PRODUCT_IR_NOT_PRELOADED") }

        val outcome = service.accrueAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.failed).isEqualTo(1)
        assertThat(outcome.irRefused).isZero()
        assertThat(outcome.complete).isFalse()
        assertThat(outcome.firstFailure).contains("PRODUCT_IR_NOT_PRELOADED")
        verify(exactly = 0) { accrualRepo.save(any()) }
    }

    @Test
    fun `a deterministic refusal saves no accrual, is counted apart, and the run is NOT complete`() {
        stubAccrualWorld()
        ir.accrual = { throw ProductIrDecisionRefusedException("PRODUCT_IR_RULE_UNMAPPED:bonus", deterministic = true) }

        val outcome = service.accrueAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.irRefused).isEqualTo(1)
        assertThat(outcome.failed).isZero()
        assertThat(outcome.accrued).isZero()
        // A refused account accrued nothing: never reported complete (the ledger holds the day).
        assertThat(outcome.complete).isFalse()
        assertThat(outcome.firstFailure).isNull()
        verify(exactly = 0) { accrualRepo.save(any()) }
    }

    @Test
    fun `a fresh claim is capitalised at the IR's gross, and that gross is frozen with the claim`() {
        stubCapitalizationWorld()
        every { accrualRepo.findPendingCapitalization(accountId, "SAVINGS", date) } returns
            Uni.createFrom().item(listOf(accrual("100.000000")))
        ir.gross = { BigDecimal("99.99") }

        val cap = service.capitalize(accountId, "SAVINGS", date).await().indefinitely()

        assertThat(cap.grossAmount).isEqualByComparingTo("99.99")
        assertThat(claimedGross.captured).isEqualByComparingTo("99.99")
        assertThat(posting.captured.gross.amount).isEqualByComparingTo("99.99")
        assertThat(ir.lastConfigIds).containsExactly(config.id)
    }

    @Test
    fun `a negative IR gross is refused before the claim, so every accrual stays ACCRUING`() {
        stubCapitalizationWorld()
        every { accrualRepo.findPendingCapitalization(accountId, "SAVINGS", date) } returns
            Uni.createFrom().item(listOf(accrual("100.000000")))
        ir.gross = { BigDecimal("-0.01") }

        assertThatThrownBy { service.capitalize(accountId, "SAVINGS", date).await().indefinitely() }
            .hasMessageContaining("NEGATIVE gross")

        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an IR zero for a zero total is claimed and saved with a frozen zero, and nothing is posted`() {
        stubCapitalizationWorld()
        every { accrualRepo.findPendingCapitalization(accountId, "SAVINGS", date) } returns
            Uni.createFrom().item(listOf(accrual("0.000000")))
        ir.gross = { BigDecimal.ZERO }

        val cap = service.capitalize(accountId, "SAVINGS", date).await().indefinitely()

        assertThat(cap.grossAmount).isEqualByComparingTo("0")
        assertThat(cap.taxAmount).isEqualByComparingTo("0")
        assertThat(claimedGross.captured).isEqualByComparingTo("0")
        assertThat(ir.grossCalls).isEqualTo(1)
        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
        verify(exactly = 1) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a claimed retry replays the frozen gross and never asks the IR again`() {
        stubCapitalizationWorld()
        val claimed = accrual("100.000000")
            .copy(
                status = AccrualStatus.CAPITALIZING,
                claimedPeriodTo = date,
                claimedSynthetic = false,
                claimedGrossAmount = BigDecimal("98.76"),
            )
        every { accrualRepo.findClaimedForCapitalization(accountId, "SAVINGS") } returns
            Uni.createFrom().item(listOf(claimed))
        // A mode change or refusal between the crash and the retry must not matter.
        ir.gross = { throw ProductIrDecisionRefusedException("PRODUCT_IR_NOT_PRELOADED") }

        val cap = service.capitalize(accountId, "SAVINGS", date).await().indefinitely()

        assertThat(cap.grossAmount).isEqualByComparingTo("98.76")
        assertThat(posting.captured.gross.amount).isEqualByComparingTo("98.76")
        assertThat(ir.grossCalls).isZero()
        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a claim from before V23 (no frozen gross) retries at the legacy rounding and never asks the IR`() {
        stubCapitalizationWorld()
        val claimed = accrual("100.004999")
            .copy(
                status = AccrualStatus.CAPITALIZING,
                claimedPeriodTo = date,
                claimedSynthetic = false,
                claimedGrossAmount = null,
            )
        every { accrualRepo.findClaimedForCapitalization(accountId, "SAVINGS") } returns
            Uni.createFrom().item(listOf(claimed))
        ir.gross = { BigDecimal("77.77") }

        val cap = service.capitalize(accountId, "SAVINGS", date).await().indefinitely()

        assertThat(cap.grossAmount).isEqualByComparingTo("100.00")
        assertThat(posting.captured.gross.amount).isEqualByComparingTo("100.00")
        assertThat(ir.grossCalls).isZero()
    }

    @Test
    fun `a deterministic capitalisation refusal posts nothing, is counted apart, and the run is NOT complete`() {
        stubCapitalizationWorld()
        every { accrualRepo.findAccountsWithPendingCapitalization(date) } returns
            Uni.createFrom().item(listOf(accountId to "SAVINGS"))
        every { accrualRepo.findPendingCapitalization(accountId, "SAVINGS", date) } returns
            Uni.createFrom().item(listOf(accrual("100.000000")))
        ir.gross = { throw ProductIrDecisionRefusedException("PRODUCT_IR_RULE_UNMAPPED:capitalise-rule", true) }

        val outcome = service.capitalizeAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.irRefused).isEqualTo(1)
        assertThat(outcome.failed).isZero()
        assertThat(outcome.complete).isFalse()
        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
    }
}
