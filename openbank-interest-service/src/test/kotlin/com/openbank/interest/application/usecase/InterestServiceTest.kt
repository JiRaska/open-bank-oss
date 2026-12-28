// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.interest.application.port.out.AccountDirectoryPort
import com.openbank.interest.application.port.out.AccountPage
import com.openbank.interest.application.port.out.AccountSnapshot
import com.openbank.interest.application.port.out.BalanceSnapshot
import com.openbank.interest.application.port.out.CapitalizationPosting
import com.openbank.interest.application.port.out.CapitalizationReceipt
import com.openbank.interest.application.port.out.InterestAccrualRepository
import com.openbank.interest.application.port.out.InterestAccrualTransaction
import com.openbank.interest.application.port.out.InterestCapitalizationRepository
import com.openbank.interest.application.port.out.InterestRateConfigRepository
import com.openbank.interest.application.port.out.LedgerPostingPort
import com.openbank.interest.application.port.out.TaxProfilePort
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.AccrualStatus
import com.openbank.interest.domain.model.AccrualSummary
import com.openbank.interest.domain.model.DayCount
import com.openbank.interest.domain.model.InterestAccrual
import com.openbank.interest.domain.model.InterestCapitalization
import com.openbank.interest.domain.model.InterestRateConfig
import com.openbank.interest.domain.model.InterestRateType
import com.openbank.interest.domain.model.RateConfigNotFoundException
import com.openbank.interest.domain.model.RateIndex
import com.openbank.interest.domain.tax.TaxProfile
import com.openbank.interest.domain.tax.TaxResidency
import com.openbank.interest.domain.tax.TaxpayerType
import com.openbank.interest.domain.tax.WithholdingTax
import com.openbank.interest.domain.tax.WithholdingTreatment
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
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

@Suppress("LargeClass") // one test class mirrors one large use-case class (InterestService)
class InterestServiceTest {

    private val clock = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC)
    private val configRepo = mockk<InterestRateConfigRepository>()
    private val accrualRepo = mockk<InterestAccrualRepository>()
    private val accrualTransactions = mockk<InterestAccrualTransaction>().also { transactions ->
        every { transactions.withAccrual(any()) } answers { firstArg<() -> Uni<InterestAccrual>>().invoke() }
    }
    private val capitalizationRepo = mockk<InterestCapitalizationRepository>()
    private val taxProfilePort = mockk<TaxProfilePort>()
    private val ledgerPostingPort = mockk<LedgerPostingPort>()
    private val accountDirectoryPort = mockk<AccountDirectoryPort>()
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
    ).also { it.accrualTransactions = accrualTransactions }

    // Captures of the single-transaction capitalization write, filled by stubCapitalization().
    private val capSlot: CapturingSlot<InterestCapitalization> = slot()
    private val whtSlot: CapturingSlot<WithholdingTax> = slot()
    private val eventSlot: CapturingSlot<OutboxMessage> = slot()
    private val accrualIdsSlot: CapturingSlot<List<UUID>> = slot()

    /** Captures the ADR-0033 §D credit leg handed to the ledger, filled by stubCapitalization(). */
    private val postingSlot: CapturingSlot<CapitalizationPosting> = slot()

    /** Captures the ACCRUING -> CAPITALIZING claim the use case takes before it posts. */
    private val claimIdsSlot: CapturingSlot<List<UUID>> = slot()
    private val claimPeriodSlot: CapturingSlot<LocalDate> = slot()
    private val claimProfileSlot: CapturingSlot<TaxProfile> = slot()

    /**
     * The default world: nothing is CAPITALIZING, so capitalize() takes a fresh ACCRUING set and
     * claims it. The claim is the finding-2 fix — it freezes the exact accrual set the ledger is
     * about to be told about, because the idempotency key carries no amount.
     */
    private fun stubNoClaimOutstanding() {
        every { accrualRepo.findClaimedForCapitalization(any(), any()) } returns Uni.createFrom().item(emptyList())
        // capitalizeAll now sweeps for claims a previous attempt stranded before doing new work
        // (#10404). Nothing outstanding is the default for these tests.
        every { accrualRepo.findOutstandingCapitalizationClaims() } returns Uni.createFrom().item(emptyList())
        every {
            accrualRepo.claimForCapitalization(
                capture(claimIdsSlot),
                capture(claimPeriodSlot),
                capture(claimProfileSlot),
                any(),
                any(),
            )
        } returns Uni.createFrom().item(Unit)
    }

    /**
     * Stubs the profile lookup, the ledger credit leg, and the ONE atomic write the use case
     * performs: capitalization + withholding + outbox event + the guarded accrual flip all land
     * through `saveWithOutbox`, so there is nothing else for the service to call.
     */
    private fun stubCapitalization(profile: TaxProfile = TaxProfile.FAIL_SAFE_DEFAULT) {
        stubNoClaimOutstanding()
        every { taxProfilePort.resolve(any()) } returns Uni.createFrom().item(profile)
        every { ledgerPostingPort.postWithReceipt(capture(postingSlot)) } returns Uni.createFrom().nullItem()
        every {
            capitalizationRepo.saveWithOutbox(
                capture(capSlot),
                capture(whtSlot),
                capture(eventSlot),
                capture(accrualIdsSlot),
                any(),
            )
        } answers { Uni.createFrom().item(firstArg<InterestCapitalization>()) }
    }

    /** No prior accrual for any natural key — the default world for the accrue tests. */
    private fun stubNoExistingAccrual() {
        every {
            accrualRepo.findByNaturalKey(any(), any(), any(), any())
        } returns Uni.createFrom().nullItem()
    }

    @Test
    fun `accrue calculates daily rate correctly`() {
        val request = AccrualRequest(
            accountId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
            productId = "SAVINGS",
            balance = BigDecimal("1000.00"),
            currency = "EUR",
            accrualDate = LocalDate.of(2026, 1, 20),
        )
        val config = sampleConfig(annualRate = BigDecimal("0.365"), dayCount = DayCount.ACT_365)
        val accrualSlot: CapturingSlot<InterestAccrual> = slot()

        stubNoExistingAccrual()
        every {
            configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
        } returns Uni.createFrom().item(config)
        every { accrualRepo.save(capture(accrualSlot)) } returns
            Uni.createFrom().item(expectedAccrual(request, config))

        val result = service.accrue(request).await().indefinitely()

        assertThat(accrualSlot.captured.dailyRate).isEqualByComparingTo(BigDecimal("0.0010000000"))
        assertThat(accrualSlot.captured.accruedAmount).isEqualByComparingTo(BigDecimal("1.000000"))
        assertThat(result).isEqualTo(expectedAccrual(request, config))
        verify(exactly = 1) {
            configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
        }
        verify(exactly = 1) { accrualRepo.save(any()) }
    }

    @Test
    fun `accrue throws when no config found`() {
        val request = AccrualRequest(
            accountId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
            productId = "SAVINGS",
            balance = BigDecimal("1000.00"),
            currency = "EUR",
            accrualDate = LocalDate.of(2026, 1, 20),
        )

        stubNoExistingAccrual()
        every {
            configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
        } returns Uni.createFrom().nullItem()

        assertThatThrownBy { service.accrue(request).await().indefinitely() }
            .isInstanceOf(RateConfigNotFoundException::class.java)
            .hasMessage("No active rate config for product SAVINGS in currency EUR")
        verify(exactly = 0) { accrualRepo.save(any()) }
    }

    @Test
    fun `accrue replays the original accrual for the same natural key without writing (ADR-0291)`() {
        val request = AccrualRequest(
            accountId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
            productId = "SAVINGS",
            balance = BigDecimal("1000.00"),
            currency = "EUR",
            accrualDate = LocalDate.of(2026, 1, 20),
        )
        val original = expectedAccrual(request, sampleConfig(annualRate = BigDecimal("0.365")))

        every {
            accrualRepo.findByNaturalKey(request.accountId, request.accrualDate, request.productId, request.currency)
        } returns Uni.createFrom().item(original)

        val result = service.accrue(request).await().indefinitely()

        assertThat(result).isEqualTo(original)
        // The replay answers BEFORE the rate is resolved: a deactivated config must not fail it.
        verify(exactly = 0) { configRepo.findEffectiveRate(any(), any(), any(), any()) }
        verify(exactly = 0) { accrualRepo.save(any()) }
    }

    @Test
    fun `accrue recovers a lost unique race by returning the winner row (ADR-0291)`() {
        val request = AccrualRequest(
            accountId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
            productId = "SAVINGS",
            balance = BigDecimal("1000.00"),
            currency = "EUR",
            accrualDate = LocalDate.of(2026, 1, 20),
        )
        val config = sampleConfig(annualRate = BigDecimal("0.365"))
        val winner = expectedAccrual(request, config)
        val conflict = RuntimeException(
            java.sql.SQLException(
                "duplicate key value violates unique constraint " +
                    "\"interest_accruals_account_date_product_currency_key\"",
                "23505",
            ),
        )

        stubNoExistingAccrual()
        every {
            configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
        } returns Uni.createFrom().item(config)
        every { accrualRepo.save(any()) } returns Uni.createFrom().failure(conflict)
        // The recovery re-read: the natural key now resolves to the winner's row.
        every {
            accrualRepo.findByNaturalKey(request.accountId, request.accrualDate, request.productId, request.currency)
        } returnsMany listOf(Uni.createFrom().nullItem(), Uni.createFrom().item(winner))

        val result = service.accrue(request).await().indefinitely()

        assertThat(result).isEqualTo(winner)
    }

    @Test
    fun `accrue propagates a save failure that is NOT the natural-key conflict`() {
        val request = AccrualRequest(
            accountId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
            productId = "SAVINGS",
            balance = BigDecimal("1000.00"),
            currency = "EUR",
            accrualDate = LocalDate.of(2026, 1, 20),
        )
        val config = sampleConfig(annualRate = BigDecimal("0.365"))
        val boom = RuntimeException("connection reset")

        stubNoExistingAccrual()
        every {
            configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
        } returns Uni.createFrom().item(config)
        every { accrualRepo.save(any()) } returns Uni.createFrom().failure(boom)

        assertThatThrownBy { service.accrue(request).await().indefinitely() }
            .hasStackTraceContaining("connection reset")
    }

    @Test
    fun `createConfig replays the active twin for the same natural key without writing (ADR-0291)`() {
        val config = sampleConfig(annualRate = BigDecimal("0.04"))

        every {
            configRepo.findActiveTwin(config.productId, config.accountId, config.currency, config.effectiveFrom)
        } returns Uni.createFrom().item(config)

        val result = service.createConfig(config).await().indefinitely()

        assertThat(result).isEqualTo(config)
        verify(exactly = 0) { configRepo.save(any()) }
        // A replay changed nothing, so it must announce nothing.
        verify(exactly = 0) { configRepo.saveWithOutbox(any(), any()) }
    }

    @Test
    fun `createConfig persists a genuinely new config`() {
        val config = sampleConfig(annualRate = BigDecimal("0.04")).copy(
            effectiveTo = LocalDate.of(2026, 12, 31),
        )
        val saved = slot<InterestRateConfig>()

        every {
            configRepo.findActiveTwin("SAVINGS", null, "EUR", LocalDate.of(2026, 1, 1))
        } returns Uni.createFrom().nullItem()
        val event = slot<OutboxMessage>()
        every { configRepo.saveWithOutbox(capture(saved), capture(event)) } answers {
            Uni.createFrom().item(firstArg<InterestRateConfig>())
        }

        val result = service.createConfig(config).await().indefinitely()

        assertThat(result).isEqualTo(config)
        assertThat(saved.captured.productId).isEqualTo("SAVINGS")
        assertThat(saved.captured.currency).isEqualTo("EUR")
        assertThat(saved.captured.maxBalance).isEqualByComparingTo(BigDecimal("1000000.00"))
        assertThat(saved.captured.effectiveTo).isEqualTo(LocalDate.of(2026, 12, 31))
        assertThat(saved.captured.active).isTrue()
        // ADR-0314 D5: the config and its rate.changed event are one repository call — one transaction.
        verify(exactly = 1) { configRepo.saveWithOutbox(config, any()) }
        verify(exactly = 0) { configRepo.save(any()) }
        assertThat(event.captured.eventType).isEqualTo("interest.rate.changed.v1")
        assertThat(event.captured.aggregateId).isEqualTo(config.id)
        val payload = ObjectMapper().readTree(event.captured.payload)
        assertThat(payload["change"].asText()).isEqualTo("CREATED")
        assertThat(payload["annualRate"].asText()).isEqualTo("0.04")
        assertThat(payload["occurredAt"].asText()).isEqualTo(clock.instant().toString())
    }

    @Test
    fun `createConfig rejects index terms that do not describe a VARIABLE rate`() {
        val fixedWithIndex = sampleConfig(annualRate = BigDecimal("0.04"))
            .copy(rateIndex = RateIndex.PRIBOR_3M, spread = BigDecimal("0.005"))
        val indexWithoutSpread = sampleConfig(annualRate = BigDecimal("0.04"))
            .copy(rateType = InterestRateType.VARIABLE, rateIndex = RateIndex.PRIBOR_3M)

        listOf(fixedWithIndex, indexWithoutSpread).forEach { bad ->
            assertThatThrownBy { service.createConfig(bad).await().indefinitely() }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        verify(exactly = 0) { configRepo.saveWithOutbox(any(), any()) }
        verify(exactly = 0) { configRepo.findActiveTwin(any(), any(), any(), any()) }
    }

    @Test
    fun `createConfig accepts a VARIABLE rate with index and spread and puts both on the event`() {
        val config = sampleConfig(annualRate = BigDecimal("0.04"))
            .copy(rateType = InterestRateType.VARIABLE, rateIndex = RateIndex.CZEONIA, spread = BigDecimal("0.0025"))
        every {
            configRepo.findActiveTwin(config.productId, config.accountId, config.currency, config.effectiveFrom)
        } returns Uni.createFrom().nullItem()
        val event = slot<OutboxMessage>()
        every { configRepo.saveWithOutbox(any(), capture(event)) } answers {
            Uni.createFrom().item(firstArg<InterestRateConfig>())
        }

        service.createConfig(config).await().indefinitely()

        val payload = ObjectMapper().readTree(event.captured.payload)
        assertThat(payload["rateIndex"].asText()).isEqualTo("CZEONIA")
        assertThat(payload["spread"].asText()).isEqualTo("0.0025")
    }

    @Test
    fun `deactivateConfig writes the inactive config and a DEACTIVATED event together`() {
        val config = sampleConfig(annualRate = BigDecimal("0.04"))
        every { configRepo.findById(config.id) } returns Uni.createFrom().item(config)
        val saved = slot<InterestRateConfig>()
        val event = slot<OutboxMessage>()
        every { configRepo.updateWithOutbox(capture(saved), capture(event)) } answers {
            Uni.createFrom().item(firstArg<InterestRateConfig>())
        }

        service.deactivateConfig(config.id).await().indefinitely()

        assertThat(saved.captured.active).isFalse()
        verify(exactly = 0) { configRepo.update(any()) }
        val payload = ObjectMapper().readTree(event.captured.payload)
        assertThat(payload["change"].asText()).isEqualTo("DEACTIVATED")
        assertThat(payload["active"].asBoolean()).isFalse()
    }

    @Test
    fun `createConfig recovers a lost account-override race by returning the winner (ADR-0291)`() {
        val accountId = UUID.fromString("99999999-9999-9999-9999-999999999999")
        val config = sampleConfig(annualRate = BigDecimal("0.04")).copy(accountId = accountId, currency = "CZK")
        val conflict = RuntimeException(
            java.sql.SQLException(
                "duplicate key value violates unique constraint \"ux_rate_active_account\"",
                "23505",
            ),
        )

        every {
            configRepo.findActiveTwin(config.productId, config.accountId, config.currency, config.effectiveFrom)
        } returns Uni.createFrom().nullItem()
        every { configRepo.saveWithOutbox(any(), any()) } returns Uni.createFrom().failure(conflict)
        every {
            configRepo.findEffectiveRate(accountId, config.productId, LocalDate.now(clock), config.currency)
        } returns Uni.createFrom().item(config)

        val result = service.createConfig(config).await().indefinitely()

        assertThat(result).isEqualTo(config)
    }

    @Test
    fun `accrueAll walks all pages, accrues only accruable types, and returns the written count`() {
        val date = LocalDate.of(2026, 1, 20)
        val savingsA = UUID.fromString("aaaa0000-0000-0000-0000-000000000001")
        val currentB = UUID.fromString("bbbb0000-0000-0000-0000-000000000002")
        val savingsC = UUID.fromString("cccc0000-0000-0000-0000-000000000003")
        val config = sampleConfig(annualRate = BigDecimal("0.365"))

        // Two pages; a CURRENT account sits between the two SAVINGS ones and must be filtered out
        // BEFORE its balance is ever read.
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(
                items = listOf(
                    AccountSnapshot(savingsA, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(currentB, "CURRENT_PRODUCT", "CURRENT", "CZK"),
                ),
                nextCursor = "cursor-1",
            ),
        )
        every { accountDirectoryPort.listActiveAccounts("cursor-1", any()) } returns Uni.createFrom().item(
            AccountPage(
                items = listOf(AccountSnapshot(savingsC, "SAVINGS_PRODUCT", "savings", "CZK")),
                nextCursor = null,
            ),
        )
        every { accountDirectoryPort.bookedBalance(savingsA) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("1000.00"), "CZK"))
        every { accountDirectoryPort.bookedBalance(savingsC) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("2000.00"), "CZK"))
        every { configRepo.findEffectiveRate(any(), any(), date, any()) } returns Uni.createFrom().item(config)
        stubNoExistingAccrual()
        every { accrualRepo.save(any()) } answers { Uni.createFrom().item(firstArg<InterestAccrual>()) }

        val count = service.accrueAll(date).await().indefinitely()

        assertThat(count).isEqualTo(2)
        verify(exactly = 1) { accountDirectoryPort.bookedBalance(savingsA) }
        verify(exactly = 1) { accountDirectoryPort.bookedBalance(savingsC) }
        // The CURRENT account is filtered by type — its balance is never even fetched.
        verify(exactly = 0) { accountDirectoryPort.bookedBalance(currentB) }
    }

    @Test
    fun `accrueAll skips zero balance and survives a per-account accrual failure without aborting`() {
        val date = LocalDate.of(2026, 1, 20)
        val zero = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val dup = UUID.fromString("00000000-0000-0000-0000-0000000000a2")
        val ok = UUID.fromString("00000000-0000-0000-0000-0000000000a3")
        val config = sampleConfig(annualRate = BigDecimal("0.365"))

        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(
                items = listOf(
                    AccountSnapshot(zero, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(dup, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(ok, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                ),
                nextCursor = null,
            ),
        )
        every { accountDirectoryPort.bookedBalance(zero) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal.ZERO, "CZK"))
        every { accountDirectoryPort.bookedBalance(dup) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("500.00"), "CZK"))
        every { accountDirectoryPort.bookedBalance(ok) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("1000.00"), "CZK"))
        every { configRepo.findEffectiveRate(any(), any(), date, any()) } returns Uni.createFrom().item(config)
        stubNoExistingAccrual()
        // The duplicate account simulates the UNIQUE(account, date, product) violation on re-run.
        every { accrualRepo.save(match { it.accountId == dup }) } returns
            Uni.createFrom().failure(IllegalStateException("duplicate key value violates unique constraint"))
        every { accrualRepo.save(match { it.accountId == ok }) } answers
            { Uni.createFrom().item(firstArg<InterestAccrual>()) }

        val count = service.accrueAll(date).await().indefinitely()

        assertThat(count).isEqualTo(1)
        // Zero-balance account is skipped before any accrual save is attempted.
        verify(exactly = 0) { accrualRepo.save(match { it.accountId == zero }) }
    }

    @Test
    fun `capitalize sums accruals and credits gross for non-CZK (deferred withholding)`() {
        val accountId = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val productId = "SAVINGS"
        val toDate = LocalDate.of(2026, 1, 20)
        // EUR interest: §38 conversion not in v1 scope -> DEFERRED_FX, credited gross (ADR-0033 §E).
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("1.20")),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("2.30")),
        )
        stubCapitalization()

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        val result = service.capitalize(accountId, productId, toDate).await().indefinitely()

        assertThat(capSlot.captured.totalAccrued).isEqualByComparingTo(BigDecimal("3.50"))
        assertThat(capSlot.captured.grossAmount).isEqualByComparingTo(BigDecimal("3.5000"))
        assertThat(capSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal("0"))
        assertThat(capSlot.captured.capitalizedAmount).isEqualByComparingTo(BigDecimal("3.5000"))
        assertThat(capSlot.captured.periodFrom).isEqualTo(LocalDate.of(2026, 1, 18))
        assertThat(capSlot.captured.periodTo).isEqualTo(toDate)
        assertThat(whtSlot.captured.treatment).isEqualTo(WithholdingTreatment.DEFERRED_FX)
        assertThat(whtSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal("0"))
        assertThat(result.capitalizedAmount).isEqualByComparingTo(BigDecimal("3.5000"))
        // The product filter is part of the query, not a post-filter: the repo must never be asked
        // for an account's accruals across products.
        verify(exactly = 1) { accrualRepo.findPendingCapitalization(accountId, productId, toDate) }
    }

    @Test
    fun `actual ledger receipt is persisted with capitalization`() {
        val accountId = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val journalId = UUID.fromString("44444444-4444-4444-4444-444444444444")
        val toDate = LocalDate.of(2026, 1, 20)
        stubCapitalization()
        every { ledgerPostingPort.postWithReceipt(capture(postingSlot)) } returns
            Uni.createFrom().item(CapitalizationReceipt(journalId, synthetic = false))
        every { accrualRepo.findPendingCapitalization(accountId, "SAVINGS", toDate) } returns
            Uni.createFrom().item(listOf(sampleAccrual(accountId, "SAVINGS", toDate, BigDecimal("1.20"))))
        val result = service.capitalize(accountId, "SAVINGS", toDate).await().indefinitely()
        assertThat(result.ledgerEntryId).isEqualTo(journalId)
        assertThat(capSlot.captured.ledgerEntryId).isEqualTo(journalId)
        verify(exactly = 1) { ledgerPostingPort.postWithReceipt(any()) }
    }

    @Test
    fun `capitalizeAll capitalizes every pending pair and recovers a per-pair failure`() {
        val toDate = LocalDate.of(2026, 1, 20)
        val prod = "SAVINGS"
        val accountA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val accountB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        stubCapitalization()

        every { accrualRepo.findAccountsWithPendingCapitalization(toDate) } returns
            Uni.createFrom().item(listOf(accountA to prod, accountB to prod))
        // A has a pending accrual → capitalizes; B's set is empty by the time it runs (a lost race) →
        // capitalize() fails, and capitalizeAll must recover per-pair rather than abort the whole run.
        every { accrualRepo.findPendingCapitalization(accountA, prod, toDate) } returns
            Uni.createFrom().item(listOf(sampleAccrual(accountA, prod, LocalDate.of(2026, 1, 18), BigDecimal("1.50"))))
        every { accrualRepo.findPendingCapitalization(accountB, prod, toDate) } returns
            Uni.createFrom().item(emptyList())

        val count = service.capitalizeAll(toDate).await().indefinitely()

        assertThat(count).isEqualTo(1) // only A capitalized; B's failure was swallowed, not propagated
        verify(exactly = 1) { accrualRepo.findAccountsWithPendingCapitalization(toDate) }
        verify(exactly = 1) { accrualRepo.findPendingCapitalization(accountA, prod, toDate) }
        verify(exactly = 1) { accrualRepo.findPendingCapitalization(accountB, prod, toDate) }
    }

    @Test
    fun `capitalizeAllWithOutcome counts a non-closed-day pair failure, so the run is not complete`() {
        val toDate = LocalDate.of(2026, 1, 20)
        val prod = "SAVINGS"
        val accountA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val accountB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        stubCapitalization()
        every { accrualRepo.findAccountsWithPendingCapitalization(toDate) } returns
            Uni.createFrom().item(listOf(accountA to prod, accountB to prod))
        every { accrualRepo.findPendingCapitalization(accountA, prod, toDate) } returns
            Uni.createFrom().item(listOf(sampleAccrual(accountA, prod, LocalDate.of(2026, 1, 18), BigDecimal("1.50"))))
        every { accrualRepo.findPendingCapitalization(accountB, prod, toDate) } returns
            Uni.createFrom().item(emptyList())

        val outcome = service.capitalizeAllWithOutcome(toDate).await().indefinitely()

        assertThat(outcome.capitalized).isEqualTo(1)
        assertThat(outcome.refusedClosedDay).isEqualTo(0)
        assertThat(outcome.failed).describedAs("B failed for a reason that is not the closed-day 409").isEqualTo(1)
        assertThat(outcome.failureReason).isNotBlank()
        assertThat(outcome.complete).isFalse()
    }

    @Test
    fun `accrueAllWithOutcome counts accounts whose balance is unavailable, so the run is not complete`() {
        val date = LocalDate.of(2026, 1, 20)
        val a = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
        val b = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(
                items = listOf(
                    AccountSnapshot(a, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(b, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                ),
                nextCursor = null,
            ),
        )
        // account-service is down for every account: the adapter answers null.
        every { accountDirectoryPort.bookedBalance(any()) } returns Uni.createFrom().item(null as BalanceSnapshot?)

        val outcome = service.accrueAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.accrued).isEqualTo(0)
        assertThat(outcome.unavailable).isEqualTo(2)
        assertThat(outcome.failed).isEqualTo(0)
        assertThat(outcome.complete).isFalse()
        assertThat(service.accrueAll(date).await().indefinitely()).describedAs("legacy count unchanged").isEqualTo(0)
    }

    @Test
    fun `one missing balance holds the day while a real zero is skipped and the next account accrues`() {
        val date = LocalDate.of(2026, 1, 20)
        val missing = UUID.randomUUID()
        val zero = UUID.randomUUID()
        val funded = UUID.randomUUID()
        val accounts = listOf(missing, zero, funded).map { AccountSnapshot(it, "SAVINGS_PRODUCT", "SAVINGS", "CZK") }
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns
            Uni.createFrom().item(AccountPage(accounts, null))
        every { accountDirectoryPort.bookedBalance(missing) } returns Uni.createFrom().nullItem()
        every { accountDirectoryPort.bookedBalance(zero) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal.ZERO, "CZK"))
        every { accountDirectoryPort.bookedBalance(funded) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("1000.00"), "CZK"))
        every { configRepo.findEffectiveRate(funded, any(), date, any()) } returns
            Uni.createFrom().item(sampleConfig(annualRate = BigDecimal("0.365")))
        stubNoExistingAccrual()
        every { accrualRepo.save(any()) } answers { Uni.createFrom().item(firstArg<InterestAccrual>()) }

        val outcome = service.accrueAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.accrued).isEqualTo(1)
        assertThat(outcome.unavailable).isEqualTo(1)
        assertThat(outcome.failed).isZero()
        assertThat(outcome.complete).isFalse()
        verify(exactly = 1) { accrualRepo.save(match { it.accountId == funded }) }
        verify(exactly = 0) { accrualRepo.save(match { it.accountId == missing || it.accountId == zero }) }
    }

    @Test
    fun `accrueAllWithOutcome counts a thrown accrual as failed but a zero balance and a missing rate as no-ops`() {
        val date = LocalDate.of(2026, 1, 20)
        val zero = UUID.fromString("00000000-0000-0000-0000-0000000000c1")
        val noRate = UUID.fromString("00000000-0000-0000-0000-0000000000c2")
        val boom = UUID.fromString("00000000-0000-0000-0000-0000000000c3")
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(
                items = listOf(
                    AccountSnapshot(zero, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(noRate, "NO_RATE_PRODUCT", "SAVINGS", "CZK"),
                    AccountSnapshot(boom, "SAVINGS_PRODUCT", "SAVINGS", "CZK"),
                ),
                nextCursor = null,
            ),
        )
        every { accountDirectoryPort.bookedBalance(zero) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal.ZERO, "CZK"))
        every { accountDirectoryPort.bookedBalance(noRate) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("10.00"), "CZK"))
        every { accountDirectoryPort.bookedBalance(boom) } returns
            Uni.createFrom().item(BalanceSnapshot(BigDecimal("10.00"), "CZK"))
        stubNoExistingAccrual()
        every { configRepo.findEffectiveRate(noRate, any(), date, any()) } returns
            Uni.createFrom().item(null as InterestRateConfig?)
        every { configRepo.findEffectiveRate(boom, any(), date, any()) } returns
            Uni.createFrom().failure(IllegalStateException("db down"))

        val outcome = service.accrueAllWithOutcome(date).await().indefinitely()

        assertThat(outcome.failed).isEqualTo(1)
        assertThat(outcome.unavailable).isEqualTo(0)
        assertThat(outcome.firstFailure).contains(boom.toString())
    }

    @Test
    fun `a failed account listing - first page or page N - is never an empty successful run`() {
        val date = LocalDate.of(2026, 1, 20)
        val a = UUID.fromString("00000000-0000-0000-0000-0000000000d1")

        // First page fails.
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns
            Uni.createFrom().failure(IllegalStateException("account-service 503"))
        val first = service.accrueAllWithOutcome(date).await().indefinitely()
        assertThat(first.listingFailed).isTrue()
        assertThat(first.complete).describedAs("an unreadable list is not 'no accounts'").isFalse()
        assertThatThrownBy { service.accrueAll(date).await().indefinitely() }
            .hasMessageContaining("account listing failed")

        // Page 1 succeeds, page 2 (cursor) fails: nothing is accrued from a silently truncated list.
        every { accountDirectoryPort.listActiveAccounts(null, any()) } returns Uni.createFrom().item(
            AccountPage(listOf(AccountSnapshot(a, "SAVINGS_PRODUCT", "SAVINGS", "CZK")), nextCursor = "c1"),
        )
        every { accountDirectoryPort.listActiveAccounts("c1", any()) } returns
            Uni.createFrom().failure(IllegalStateException("account-service 503"))
        val pageN = service.accrueAllWithOutcome(date).await().indefinitely()
        assertThat(pageN.listingFailed).isTrue()
        assertThat(pageN.accrued).isEqualTo(0)
        assertThat(pageN.complete).isFalse()
        verify(exactly = 0) { accountDirectoryPort.bookedBalance(any()) }
    }

    @Test
    fun `capitalizeAllWithOutcome counts a stranded claim that recovery could not complete as failed`() {
        val toDate = LocalDate.of(2026, 1, 20)
        val account = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
        every { accrualRepo.findOutstandingCapitalizationClaims() } returns
            Uni.createFrom().item(listOf(Triple(account, "SAVINGS", LocalDate.of(2026, 1, 1))))
        every { accrualRepo.findClaimedForCapitalization(account, "SAVINGS") } returns
            Uni.createFrom().failure(IllegalStateException("ledger 503"))
        every { accrualRepo.findAccountsWithPendingCapitalization(toDate) } returns
            Uni.createFrom().item(emptyList())

        val outcome = service.capitalizeAllWithOutcome(toDate).await().indefinitely()

        assertThat(outcome.failed).describedAs("money frozen mid-credit is a failed pair").isEqualTo(1)
        assertThat(outcome.failureReason).contains("ledger 503")
        assertThat(outcome.complete).isFalse()
    }

    @Test
    fun `capitalizeAll returns 0 and does nothing when no pair is pending`() {
        val toDate = LocalDate.of(2026, 1, 20)
        every { accrualRepo.findOutstandingCapitalizationClaims() } returns Uni.createFrom().item(emptyList())
        every { accrualRepo.findAccountsWithPendingCapitalization(toDate) } returns
            Uni.createFrom().item(emptyList())

        assertThat(service.capitalizeAll(toDate).await().indefinitely()).isEqualTo(0)
        verify(exactly = 0) { accrualRepo.findPendingCapitalization(any(), any(), any()) }
    }

    @Test
    fun `capitalize withholds 15 percent and credits net on CZK interest`() {
        val accountId = UUID.fromString("88888888-8888-8888-8888-888888888888")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("60.00"), currency = "CZK"),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("40.00"), currency = "CZK"),
        )
        stubCapitalization() // resident individual default -> 15 %

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        val result = service.capitalize(accountId, productId, toDate).await().indefinitely()

        // gross 100.00 CZK -> base 100, tax 15, net 85.
        assertThat(capSlot.captured.grossAmount).isEqualByComparingTo(BigDecimal("100.0000"))
        assertThat(capSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal("15"))
        assertThat(capSlot.captured.netAmount).isEqualByComparingTo(BigDecimal("85.0000"))
        assertThat(capSlot.captured.capitalizedAmount).isEqualByComparingTo(BigDecimal("85.0000"))
        assertThat(whtSlot.captured.treatment).isEqualTo(WithholdingTreatment.WITHHELD)
        assertThat(whtSlot.captured.rate).isEqualByComparingTo(BigDecimal("0.15"))
        assertThat(whtSlot.captured.taxableBase).isEqualByComparingTo(BigDecimal("100"))
        assertThat(whtSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal("15"))
        assertThat(whtSlot.captured.capitalizationId).isEqualTo(capSlot.captured.id)
        assertThat(result.capitalizedAmount).isEqualByComparingTo(BigDecimal("85.0000"))
    }

    @Test
    fun `capitalization, withholding, event and accrual flip are handed to ONE transaction`() {
        val accountId = UUID.fromString("99999999-9999-9999-9999-999999999999")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("60.00"), currency = "CZK"),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("40.00"), currency = "CZK"),
        )
        stubCapitalization()

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Exactly one write call: the four legs of a credit can no longer be committed separately.
        verify(exactly = 1) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
        // ...and the accrual flip is part of that same call, carrying every source accrual.
        assertThat(accrualIdsSlot.captured).containsExactlyElementsOf(accruals.map { it.id })
        assertThat(eventSlot.captured.eventType).isEqualTo("interest.withholding.recorded.v1")
        assertThat(eventSlot.captured.aggregateId).isEqualTo(capSlot.captured.id)
        assertThat(eventSlot.captured.payload).contains("\"taxAmount\":\"15\"")
    }

    @Test
    fun `a failing single transaction surfaces the failure and writes nothing else`() {
        val accountId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("60.00"), currency = "CZK"),
        )

        stubNoClaimOutstanding()
        every { taxProfilePort.resolve(any()) } returns Uni.createFrom().item(TaxProfile.FAIL_SAFE_DEFAULT)
        every { ledgerPostingPort.postWithReceipt(any()) } returns Uni.createFrom().nullItem()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)
        // Mirrors the repo's status guard tripping (a concurrent run flipped the accruals first):
        // the whole write set rolls back, so the use case must propagate, not swallow-and-continue.
        every { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("Capitalization aborted: expected to flip 1, matched 0"))

        assertThatThrownBy { service.capitalize(accountId, productId, toDate).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Capitalization aborted")
    }

    @Test
    fun `the ledger credit leg carries gross-net-tax and the customer sub-ledger`() {
        val accountId = UUID.fromString("77777777-7777-7777-7777-777777777777")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK"),
        )
        stubCapitalization()

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Without this the bank remits withholding tax on interest it never credited (the ADR-0033
        // §D hole): the split must reach the ledger, not just interest-service's own tables.
        verify(exactly = 1) { ledgerPostingPort.postWithReceipt(any()) }
        assertThat(postingSlot.captured.accountId).isEqualTo(accountId)
        assertThat(postingSlot.captured.currency).isEqualTo("CZK")
        assertThat(postingSlot.captured.gross.amount).isEqualByComparingTo(BigDecimal("100.00"))
        assertThat(postingSlot.captured.tax.amount).isEqualByComparingTo(BigDecimal("15"))
        assertThat(postingSlot.captured.net.amount).isEqualByComparingTo(BigDecimal("85.00"))
        // gross = net + tax, so the three-leg entry balances within CZK.
        assertThat(postingSlot.captured.gross.amount)
            .isEqualByComparingTo(postingSlot.captured.net.amount.add(postingSlot.captured.tax.amount))
        // NOT isEqualByComparingTo: scale IS the property that broke (finding 1). The ledger wraps
        // every line in Money.of(amount, currencyCode) and Money refuses scale > the currency's
        // minor units, so a scale-4 gross 400s the whole capitalization. isEqualByComparingTo
        // ignores scale by construction, which is precisely why the old suite could not see it.
        assertThat(postingSlot.captured.gross.amount.scale()).isEqualTo(2)
        assertThat(postingSlot.captured.net.amount.scale()).isEqualTo(2)
    }

    @Test
    fun `a ledger failure leaves NO capitalization row (post before transaction)`() {
        val accountId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK"),
        )

        stubNoClaimOutstanding()
        every { taxProfilePort.resolve(any()) } returns Uni.createFrom().item(TaxProfile.FAIL_SAFE_DEFAULT)
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)
        every { ledgerPostingPort.postWithReceipt(any()) } returns
            Uni.createFrom().failure(IllegalStateException("ledger unavailable"))

        assertThatThrownBy { service.capitalize(accountId, productId, toDate).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("ledger unavailable")

        // The whole point of posting BEFORE the local write: a capitalization row that the GL knows
        // nothing about is unrepairable (its accruals are already CAPITALIZED, so no retry revisits
        // them). Failing here leaves the accruals CAPITALIZING — claimed, so the retry re-derives
        // the identical amount and key, and simply completes.
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
        verify(exactly = 1) { accrualRepo.claimForCapitalization(accruals.map { it.id }, toDate, any(), any(), false) }
    }

    @Test
    fun `a zero-gross period books no journal but still records the capitalization`() {
        val accountId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        // A zero-balance account still runs the accrual pass; it accrues nothing worth crediting.
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("0.00"), currency = "CZK"),
        )
        stubCapitalization()

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Every leg would be zero, and the ledger requires >=2 lines each with amount > 0.
        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
        verify(exactly = 1) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
        assertThat(capSlot.captured.grossAmount).isEqualByComparingTo(BigDecimal.ZERO)
    }

    @Test
    fun `capitalize refuses a mixed-currency accrual set instead of summing it`() {
        val accountId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc")
        val productId = "SAVINGS"
        val toDate = LocalDate.of(2026, 1, 20)
        // 100 CZK + 5 EUR is not "105" of anything, and only the CZK leg is withholdable (§E).
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK"),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("5.00"), currency = "EUR"),
        )

        stubNoClaimOutstanding()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        assertThatThrownBy { service.capitalize(accountId, productId, toDate).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("mixed-currency")
            .hasMessageContaining("[CZK, EUR]")
        // Nothing is credited, nothing is withheld, and the accruals stay ACCRUING for an operator:
        // the currency check runs BEFORE the claim, so there is nothing to unwind.
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { taxProfilePort.resolve(any()) }
    }

    @Test
    fun `a single currency in mixed casing is one currency, not a mixed set`() {
        val accountId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("60.00"), currency = "czk"),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("40.00"), currency = "CZK"),
        )
        stubCapitalization()

        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Normalized to the canonical code, and still withheld as CZK interest.
        assertThat(capSlot.captured.currency).isEqualTo("CZK")
        assertThat(whtSlot.captured.currency).isEqualTo("CZK")
        assertThat(whtSlot.captured.treatment).isEqualTo(WithholdingTreatment.WITHHELD)
        assertThat(capSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal("15"))
    }

    @Test
    fun `capitalize throws when no pending accruals`() {
        val accountId = UUID.fromString("44444444-4444-4444-4444-444444444444")
        val productId = "SAVINGS"
        val toDate = LocalDate.of(2026, 1, 20)

        stubNoClaimOutstanding()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(emptyList())

        assertThatThrownBy { service.capitalize(accountId, productId, toDate).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("No pending accruals to capitalize")
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
    }

    // --- The claim (finding 2: the idempotency key is amount-blind) ----------------------------

    @Test
    fun `capitalize claims the accrual set BEFORE it tells the ledger anything`() {
        val accountId = UUID.fromString("12121212-1212-1212-1212-121212121212")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK"),
        )
        stubCapitalization()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Order is the whole fix: the ledger's idempotency key carries no amount, so the set the
        // ledger is told about must be frozen before it is told. Claiming after the post would
        // leave the same window open.
        verifyOrder {
            accrualRepo.claimForCapitalization(any(), any(), any(), any(), any())
            ledgerPostingPort.postWithReceipt(any())
            capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any())
        }
        assertThat(claimIdsSlot.captured).containsExactlyElementsOf(accruals.map { it.id })
        assertThat(claimPeriodSlot.captured).isEqualTo(toDate)
        // #1355: the claim also freezes the resolved tax profile, so a later retry replays it.
        assertThat(claimProfileSlot.captured).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
    }

    @Test
    fun `a crashed attempt is recovered by a plain retry, on the SAME claimed set and amount`() {
        // The finding-2 scenario. First attempt: gross 100, ledger posts J(key, 100), the pod dies
        // before saveWithOutbox commits. A missed-day accrual for an EARLIER date is then
        // backfilled. Before the claim, the retry re-read `ACCRUING AND accrualDate <= toDate`
        // (no lower bound), summed 120, replayed the SAME amount-blind key, got J(100) back from
        // findByIdempotencyKey without any amount check, and committed a cap row for 120. The GL
        // moved 100. The remittance then paid real cash on 20 CZK nobody was credited.
        val accountId = UUID.fromString("13131313-1313-1313-1313-131313131313")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        val claimed = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK")
                .copy(status = AccrualStatus.CAPITALIZING, claimedPeriodTo = toDate, claimedSynthetic = false),
        )
        stubCapitalization()
        every { accrualRepo.findClaimedForCapitalization(accountId, productId) } returns
            Uni.createFrom().item(claimed)

        val result = service.capitalize(accountId, productId, toDate).await().indefinitely()

        // The retry credits the CLAIMED 100, not 100 + the backfill: the claimed set is the only
        // thing it looks at, so the amount matches the journal the interrupted attempt booked.
        assertThat(result.grossAmount).isEqualByComparingTo(BigDecimal("100.00"))
        assertThat(postingSlot.captured.gross.amount).isEqualByComparingTo(BigDecimal("100.00"))
        // The pending query is never even reached, so the backfilled accrual cannot leak in. It
        // stays ACCRUING and falls into the next period — which is the correct answer.
        verify(exactly = 0) { accrualRepo.findPendingCapitalization(any(), any(), any()) }
        // Already claimed: re-claiming would trip the ACCRUING guard and wedge the recovery.
        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
        // ...and the credit still completes. A claimed set is never a wedge.
        verify(exactly = 1) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a retry replays the tax profile frozen at claim, not a freshly resolved one (issue #1355)`() {
        // #1355: capitalize() froze the accrual set (gross) at claim but re-resolved the tax profile on
        // every attempt. If the account's tax attributes changed between a crashed post and the retry,
        // the ledger idempotently replayed the ORIGINAL journal while the withholding row was recomputed
        // from the NEW profile — GL and row disagreeing on the tax split. The claim now snapshots the
        // profile; the retry must recompute from THAT, never a fresh resolve.
        val accountId = UUID.fromString("15151515-1515-1515-1515-151515151515")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        // Profile frozen at claim (attempt 1): a legal entity — interest is NOT withheld (§36).
        val frozen = TaxProfile(TaxpayerType.LEGAL_ENTITY, TaxResidency.RESIDENT)
        val claimed = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK")
                .copy(
                    status = AccrualStatus.CAPITALIZING,
                    claimedPeriodTo = toDate,
                    claimedTaxProfile = frozen,
                    claimedSynthetic = false,
                ),
        )
        // resolve(any()) returns FAIL_SAFE_DEFAULT — an INDIVIDUAL, 15 % WITHHELD: the "changed" profile.
        stubCapitalization()
        every { accrualRepo.findClaimedForCapitalization(accountId, productId) } returns
            Uni.createFrom().item(claimed)

        service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Uses the FROZEN legal-entity profile: NOT_WITHHELD, zero tax, net == gross. Had it re-resolved,
        // it would have withheld 15 (the individual default) — the exact row-vs-GL divergence #1355 closes.
        assertThat(whtSlot.captured.treatment).isEqualTo(WithholdingTreatment.NOT_WITHHELD)
        assertThat(whtSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(capSlot.captured.taxAmount).isEqualByComparingTo(BigDecimal.ZERO)
        assertThat(capSlot.captured.netAmount).isEqualByComparingTo(BigDecimal("100"))
        // The freeze, proven directly: a retry never re-resolves the profile.
        verify(exactly = 0) { taxProfilePort.resolve(any()) }
    }

    @Test
    fun `a claim held for a different period end is refused, not silently re-keyed`() {
        val accountId = UUID.fromString("14141414-1414-1414-1414-141414141414")
        val productId = "SAVINGS_CZK"
        val claimed = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("100.00"), currency = "CZK")
                .copy(status = AccrualStatus.CAPITALIZING, claimedPeriodTo = LocalDate.of(2026, 1, 20)),
        )
        every { accrualRepo.findClaimedForCapitalization(accountId, productId) } returns
            Uni.createFrom().item(claimed)

        // periodTo is part of the idempotency key, so completing this claim to 2026-02-20 would
        // mint a SECOND key and post a SECOND journal for interest the first attempt may already
        // have credited.
        assertThatThrownBy {
            service.capitalize(accountId, productId, LocalDate.of(2026, 2, 20)).await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("already CAPITALIZING")
            .hasMessageContaining("2026-01-20")

        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
    }

    // --- Negative gross (finding 3) --------------------------------------------------------------

    @Test
    fun `a negative gross is refused loudly instead of silently skipping the GL`() {
        val accountId = UUID.fromString("15151515-1515-1515-1515-151515151515")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        // Reachable: interest_rate_configs.annual_rate has no CHECK and createConfig does not
        // validate, so a negative rate accrues negative interest.
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("-10.00"), currency = "CZK"),
        )
        stubNoClaimOutstanding()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        assertThatThrownBy { service.capitalize(accountId, productId, toDate).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("NEGATIVE gross")
            .hasMessageContaining("-10.00 CZK")

        // The old code returned Unit here and committed the capitalization anyway: the row said the
        // customer had been CHARGED while the GL recorded nothing. Nothing may commit, and the
        // accruals must stay claimable so an operator can fix the rate and re-run.
        verify(exactly = 0) { ledgerPostingPort.postWithReceipt(any()) }
        verify(exactly = 0) { capitalizationRepo.saveWithOutbox(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { accrualRepo.claimForCapitalization(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { taxProfilePort.resolve(any()) }
    }

    @Test
    fun `gross is rounded to the currency's minor units, not to scale 4`() {
        val accountId = UUID.fromString("16161616-1616-1616-1616-161616161616")
        val productId = "SAVINGS_CZK"
        val toDate = LocalDate.of(2026, 1, 20)
        // Accruals carry scale-6 daily amounts; their sum is 100.004999, which used to reach the
        // ledger as 100.0050 (scale 4) and 400 every time.
        val accruals = listOf(
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 18), BigDecimal("60.002500"), currency = "CZK"),
            sampleAccrual(accountId, productId, LocalDate.of(2026, 1, 19), BigDecimal("40.002499"), currency = "CZK"),
        )
        stubCapitalization()
        every { accrualRepo.findPendingCapitalization(accountId, productId, toDate) } returns
            Uni.createFrom().item(accruals)

        val result = service.capitalize(accountId, productId, toDate).await().indefinitely()

        // Scale asserted explicitly — isEqualByComparingTo would pass on 100.0050 too.
        assertThat(result.grossAmount.scale()).isEqualTo(2)
        assertThat(result.grossAmount).isEqualByComparingTo(BigDecimal("100.00"))
        assertThat(result.netAmount.scale()).isEqualTo(2)
        // The raw accrual sum is preserved at full precision: it is a measurement, not money, and
        // V6's partial index keys on it.
        assertThat(capSlot.captured.totalAccrued).isEqualByComparingTo(BigDecimal("100.004999"))
        // The cap row and the ledger MUST carry the identical figures — rounding once, here, is
        // what guarantees it. Rounding at the adapter would leave them up to 0.005 apart.
        assertThat(postingSlot.captured.gross.amount).isEqualTo(capSlot.captured.grossAmount)
        assertThat(postingSlot.captured.net.amount).isEqualTo(capSlot.captured.netAmount)
        // The tax figure is whole-CZK by policy (scale 0 on the row); the ledger leg is Money and so
        // carries the currency scale (15.00). Same value, and the leg's scale is what the ledger takes.
        assertThat(postingSlot.captured.tax.amount).isEqualByComparingTo(capSlot.captured.taxAmount)
        assertThat(postingSlot.captured.tax.amount.scale()).isEqualTo(2)
    }

    @Test
    fun `getSummary returns correct totals`() {
        val accountId = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val from = LocalDate.of(2026, 1, 1)
        val to = LocalDate.of(2026, 1, 31)
        val accruals = listOf(
            sampleAccrual(accountId, "SAVINGS", LocalDate.of(2026, 1, 5), BigDecimal("1.25")),
            sampleAccrual(accountId, "SAVINGS", LocalDate.of(2026, 1, 10), BigDecimal("2.75")),
        )

        every { accrualRepo.findByAccountId(accountId, from, to) } returns Uni.createFrom().item(accruals)

        val result = service.getSummary(accountId, from, to).await().indefinitely()

        assertThat(result).isEqualTo(
            AccrualSummary(
                accountId = accountId,
                totalAccrued = BigDecimal("4.00"),
                currency = "EUR",
                fromDate = from,
                toDate = to,
                accrualCount = 2,
            ),
        )
        verify(exactly = 1) { accrualRepo.findByAccountId(accountId, from, to) }
    }

    @Test
    fun `deactivateConfig throws when not found`() {
        val id = UUID.fromString("66666666-6666-6666-6666-666666666666")

        every { configRepo.findById(id) } returns Uni.createFrom().nullItem()

        assertThatThrownBy { service.deactivateConfig(id).await().indefinitely() }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("Config not found")
        verify(exactly = 0) { configRepo.update(any()) }
    }

    @Test
    fun `getAccruals delegates to repo`() {
        val accountId = UUID.fromString("77777777-7777-7777-7777-777777777777")
        val from = LocalDate.of(2026, 1, 1)
        val to = LocalDate.of(2026, 1, 31)
        val accruals = listOf(sampleAccrual(accountId, "SAVINGS", LocalDate.of(2026, 1, 15), BigDecimal("1.11")))

        every { accrualRepo.findByAccountId(accountId, from, to) } returns Uni.createFrom().item(accruals)

        val result = service.getAccruals(accountId, from, to).await().indefinitely()

        assertThat(result).isEqualTo(accruals)
        verify(exactly = 1) { accrualRepo.findByAccountId(accountId, from, to) }
    }

    private fun sampleConfig(annualRate: BigDecimal, dayCount: DayCount = DayCount.ACT_365) = InterestRateConfig(
        id = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
        productId = "SAVINGS",
        currency = "EUR",
        rateType = InterestRateType.FIXED,
        annualRate = annualRate,
        minBalance = BigDecimal.ZERO,
        maxBalance = BigDecimal("1000000.00"),
        dayCount = dayCount,
        effectiveFrom = LocalDate.of(2026, 1, 1),
        effectiveTo = null,
        active = true,
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        updatedAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )

    private fun expectedAccrual(request: AccrualRequest, config: InterestRateConfig) = InterestAccrual(
        id = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"),
        accountId = request.accountId,
        productId = request.productId,
        configId = config.id,
        accrualDate = request.accrualDate,
        balance = request.balance,
        dailyRate = BigDecimal("0.0010000000"),
        accruedAmount = BigDecimal("1.000000"),
        currency = request.currency,
        status = AccrualStatus.ACCRUING,
        capitalizedAt = null,
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )

    private fun sampleAccrual(
        accountId: UUID,
        productId: String,
        accrualDate: LocalDate,
        accruedAmount: BigDecimal,
        currency: String = "EUR",
    ) = InterestAccrual(
        id = UUID.randomUUID(),
        accountId = accountId,
        productId = productId,
        configId = UUID.randomUUID(),
        accrualDate = accrualDate,
        balance = BigDecimal("1000.00"),
        dailyRate = BigDecimal("0.0010000000"),
        accruedAmount = accruedAmount,
        currency = currency,
        status = AccrualStatus.ACCRUING,
        capitalizedAt = null,
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )
}
