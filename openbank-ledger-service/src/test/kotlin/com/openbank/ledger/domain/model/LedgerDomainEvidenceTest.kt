// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.domain.model

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.payment.InstructionType
import com.openbank.libs.domain.payment.PaymentRail
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class LedgerDomainEvidenceTest {
    private val id = UUID.fromString("00000000-0000-0000-0000-000000000401")
    private val parentId = UUID.fromString("00000000-0000-0000-0000-000000000402")
    private val at = Instant.parse("2026-11-29T07:30:00Z")
    private val date = LocalDate.of(2026, 11, 28)

    private fun line(
        code: String = "1100",
        name: String = "Bank nostro",
        type: GlAccountType = GlAccountType.ASSET,
        currency: String = "CZK",
        debit: String = "125.50",
        credit: String = "25.50",
    ) = TrialBalanceLine(
        glAccountId = id,
        code = code,
        name = name,
        type = type,
        currency = currency,
        totalDebit = BigDecimal(debit),
        totalCredit = BigDecimal(credit),
    )

    @Test
    fun `GL account preserves display identity and exact deposit-control vocabulary`() {
        val account = GlAccount(
            id = id,
            code = "2101",
            name = "Customer EUR deposits",
            type = GlAccountType.LIABILITY,
            currency = CurrencyCode.EUR,
            parentId = parentId,
            isLeaf = true,
            isEnabled = true,
            createdAt = at,
        )

        assertThat(account.id).isEqualTo(id)
        assertThat(account.code).isEqualTo("2101")
        assertThat(account.name).isEqualTo("Customer EUR deposits")
        assertThat(account.parentId).isEqualTo(parentId)
        assertThat(account.createdAt).isEqualTo(at)
        assertThat(account.isDepositControl).isTrue()
        assertThat(GlAccount.DEPOSIT_CONTROL_CODES).containsExactlyInAnyOrder("2100", "2101", "2102", "2103")
    }

    @Test
    fun `tie-out run preserves measured counts and source-set fingerprint`() {
        val run = TieOutRunRecord(
            id = id,
            asOf = date,
            runAt = at,
            status = TieOutRunStatus.BREAK,
            accountsChecked = 12,
            breaks = 2,
            errors = 1,
            startedAt = at.minusSeconds(30),
            journalCount = 345,
            journalFingerprint = "b".repeat(64),
        )

        assertThat(run.id).isEqualTo(id)
        assertThat(run.asOf).isEqualTo(date)
        assertThat(run.runAt).isEqualTo(at)
        assertThat(run.status).isEqualTo(TieOutRunStatus.BREAK)
        assertThat(run.accountsChecked).isEqualTo(12)
        assertThat(run.breaks).isEqualTo(2)
        assertThat(run.errors).isEqualTo(1)
        assertThat(run.startedAt).isEqualTo(at.minusSeconds(30))
        assertThat(run.journalCount).isEqualTo(345)
        assertThat(run.journalFingerprint).isEqualTo("b".repeat(64))
    }

    @Test
    fun `journal origin preserves authenticated payment and reversal lineage`() {
        val reversalOf = UUID.fromString("00000000-0000-0000-0000-000000000403")
        val origin = JournalOrigin(
            kind = JournalOriginKind.PAYMENT_TRANSACTION,
            sourceRecordId = id,
            authenticatedSubmitter = "service-account-openbank-services",
            rail = PaymentRail.SEPA_INST,
            instructionType = InstructionType.ONE_OFF,
            reversalOfTransactionId = reversalOf,
        )

        assertThat(origin.kind).isEqualTo(JournalOriginKind.PAYMENT_TRANSACTION)
        assertThat(origin.sourceRecordId).isEqualTo(id)
        assertThat(origin.authenticatedSubmitter).isEqualTo("service-account-openbank-services")
        assertThat(origin.rail).isEqualTo(PaymentRail.SEPA_INST)
        assertThat(origin.instructionType).isEqualTo(InstructionType.ONE_OFF)
        assertThat(origin.reversalOfTransactionId).isEqualTo(reversalOf)
    }

    @Test
    fun `accounting mapping preserves the resolved GL code`() {
        val mapping = AccountingClassMapping(
            accountingClass = "INTERBANK_PLACEMENT",
            role = AccountingRole.PRINCIPAL,
            currencyCode = "CZK",
            glAccountId = id,
            glCode = "1100",
        )

        assertThat(mapping.accountingClass).isEqualTo("INTERBANK_PLACEMENT")
        assertThat(mapping.role).isEqualTo(AccountingRole.PRINCIPAL)
        assertThat(mapping.currencyCode).isEqualTo("CZK")
        assertThat(mapping.glAccountId).isEqualTo(id)
        assertThat(mapping.glCode).isEqualTo("1100")
    }

    @Test
    fun `trial-balance lines retain names currencies and constituent sub-ledger rows`() {
        val subLedger = SubLedgerBalance(
            subAccountId = parentId,
            currency = "EUR",
            totalDebit = BigDecimal("20.00"),
            totalCredit = BigDecimal("80.00"),
        )
        val tieOut = ControlAccountTieOut(
            controlAccountId = id,
            currency = "EUR",
            asOf = date,
            glNet = BigDecimal("60.00"),
            subLedgerNet = BigDecimal("60.00"),
            delta = BigDecimal.ZERO,
            lines = listOf(subLedger),
        )
        val accountBalance = AccountCurrencyBalance(
            code = "2101",
            currency = "EUR",
            asOf = date,
            totalDebit = BigDecimal("20.00"),
            totalCredit = BigDecimal("80.00"),
        )
        val trialBalanceLine = line(name = "Customer EUR deposits", currency = "EUR")

        assertThat(trialBalanceLine.name).isEqualTo("Customer EUR deposits")
        assertThat(trialBalanceLine.currency).isEqualTo("EUR")
        assertThat(subLedger.currency).isEqualTo("EUR")
        assertThat(tieOut.currency).isEqualTo("EUR")
        assertThat(tieOut.lines).containsExactly(subLedger)
        assertThat(accountBalance.code).isEqualTo("2101")
        assertThat(accountBalance.currency).isEqualTo("EUR")
        assertThat(accountBalance.net).isEqualByComparingTo("-60.00")
    }

    @Test
    fun `accounting day and closed period retain their maker attribution`() {
        val day = AccountingDayRecord.open(date, at, "operator-maker", id)
        val period = PeriodType.MONTH.of(date)
        val draft = ClosedPeriodRecord.draftOf(
            trialBalance = PeriodTrialBalance(period, listOf(line())),
            computedAt = at,
            id = id,
            draftedBy = "operator-maker",
        )

        assertThat(day.openedBy).isEqualTo("operator-maker")
        assertThat(day.id).isEqualTo(id)
        assertThat(draft.draftedBy).isEqualTo("operator-maker")
        assertThat(ClosedPeriodStatus.DRAFT.acceptsPostings).isTrue()
        assertThat(ClosedPeriodStatus.FROZEN.acceptsPostings).isFalse()
    }

    @Test
    fun `verification result preserves both hashes and independent verdicts`() {
        val period = PeriodType.MONTH.of(date)
        val verification = ClosedPeriodVerification(
            period = period,
            status = ClosedPeriodStatus.FROZEN,
            recordedHash = "c".repeat(64),
            recomputedHash = "d".repeat(64),
            matches = false,
            balanced = true,
            recomputedAt = at,
        )
        val yearToDate = YearToDateTrialBalance(
            balance = PeriodTrialBalance(period, listOf(line())),
            from = LocalDate.of(2026, 1, 1),
            to = date,
            sourcePeriods = listOf("MONTH:2026-10", "MONTH:2026-11"),
            sourceContentHashes = listOf("e".repeat(64), "f".repeat(64)),
        )

        assertThat(verification.period).isEqualTo(period)
        assertThat(verification.recordedHash).isEqualTo("c".repeat(64))
        assertThat(verification.recomputedHash).isEqualTo("d".repeat(64))
        assertThat(verification.matches).isFalse()
        assertThat(verification.balanced).isTrue()
        assertThat(verification.copy(matches = true, balanced = false).matches).isTrue()
        assertThat(verification.copy(matches = true, balanced = false).balanced).isFalse()
        assertThat(verification.recomputedAt).isEqualTo(at)
        assertThat(yearToDate.sourcePeriods).containsExactly("MONTH:2026-10", "MONTH:2026-11")
        assertThat(yearToDate.sourceContentHashes).containsExactly("e".repeat(64), "f".repeat(64))
    }

    @Test
    fun `fiscal-year evidence retains source lines and section totals`() {
        val asset = line(code = "1100", debit = "100.00", credit = "0")
        val liability = line(
            code = "2100",
            name = "Customer deposits",
            type = GlAccountType.LIABILITY,
            debit = "0",
            credit = "100.00",
        )
        val balance = FiscalYearTrialBalance(2026, listOf(asset, liability))

        assertThat(balance.fiscalYear).isEqualTo(2026)
        assertThat(balance.lines).containsExactly(asset, liability)
        assertThat(balance.sections).hasSize(2)
        assertThat(balance.sections[0].type).isEqualTo(GlAccountType.ASSET)
        assertThat(balance.sections[0].totalDebit).isEqualByComparingTo("100.00")
        assertThat(balance.sections[0].totalCredit).isEqualByComparingTo("0")
        assertThat(balance.sections[0].net).isEqualByComparingTo("100.00")
        assertThat(balance.sections[1].type).isEqualTo(GlAccountType.LIABILITY)
        assertThat(balance.sections[1].net).isEqualByComparingTo("-100.00")
    }
}
