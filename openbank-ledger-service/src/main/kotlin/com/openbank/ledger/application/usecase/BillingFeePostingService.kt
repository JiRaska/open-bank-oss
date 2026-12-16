// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.application.usecase

import com.openbank.ledger.application.port.`in`.GetJournalQuery
import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.LedgerUseCase
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.application.port.out.BillingFeeIntent
import com.openbank.ledger.application.port.out.BillingFeeIntentPort
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalLine
import com.openbank.ledger.domain.model.JournalOrigin
import com.openbank.ledger.domain.model.JournalOriginKind
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.JournalStatus
import com.openbank.ledger.domain.model.checkConflict
import com.openbank.ledger.domain.model.requireValid
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

data class BillingFeeCharge(
    val key: String,
    val pocketId: UUID,
    val accountingClass: String,
    val amount: BigDecimal,
    val currency: String,
)

@ApplicationScoped
class BillingFeePostingService(
    private val book: PensionBookIdentity,
    private val clock: AccountingClock,
    private val classes: AccountingClassService,
    private val intents: BillingFeeIntentPort,
    private val ledger: LedgerUseCase,
) {
    suspend fun charge(request: BillingFeeCharge, synthetic: Boolean): JournalEntry {
        requireBankAndKey(request.key, reversal = false)
        requireValid(request.accountingClass in DEPOSIT_CLASSES) { "Unsupported fee pocket accounting class" }
        val currency = CurrencyCode.of(request.currency)
        requireValid(request.currency == currency.code && request.amount.signum() > 0) { "Invalid fee money" }
        val amount = request.amount.stripTrailingZeros()
        requireValid(
            amount.scale() <= currency.defaultFractionDigits &&
                amount.precision().toLong() - amount.scale() <= LEDGER_INTEGER_DIGITS,
        ) {
            "Fee amount is outside ledger precision"
        }
        val fingerprint =
            fingerprint("charge", request.pocketId, request.accountingClass, amount, currency.code, synthetic)
        val intent = (
            intents.find(request.key) ?: intents.reserve(
                request.key,
                BillingFeeIntent(
                    fingerprint,
                    clock.today(),
                    classes.resolve(request.accountingClass, "PRINCIPAL", currency.code).glAccountId,
                    classes.resolve("FEE_INCOME_ACCOUNT", "FEE_INCOME", currency.code).glAccountId,
                ),
            )
            ).requireFingerprint(fingerprint)
        val lines = listOf(
            line(intent.pocketGlId, JournalSide.DEBIT, amount, currency.code, request.pocketId),
            line(intent.incomeGlId, JournalSide.CREDIT, amount, currency.code),
        )
        return post(request.key, intent, lines, synthetic)
    }

    suspend fun reverse(key: String, journalId: UUID, synthetic: Boolean): JournalEntry {
        requireBankAndKey(key, reversal = true)
        checkConflict(intents.ownsCharge(journalId)) { "Original is not a dedicated billing fee" }
        val original = ledger.getJournal(GetJournalQuery(journalId))
        checkConflict(isDedicatedCharge(original, synthetic)) { "Original is not an eligible billing fee" }
        val pocket = original.lines.singleOrNull { it.side == JournalSide.DEBIT && it.subAccountId != null }
        val income = original.lines.singleOrNull { it.side == JournalSide.CREDIT && it.subAccountId == null }
        checkConflict(
            original.lines.size == 2 &&
                pocket != null &&
                income != null &&
                pocket.amount == income.amount &&
                pocket.amount == pocket.baseAmount &&
                income.amount == income.baseAmount &&
                pocket.fxRate == null &&
                income.fxRate == null,
        ) { "Original billing journal is not a two-line fee" }
        checkNotNull(pocket)
        checkNotNull(income)
        val fingerprint = fingerprint("reverse", journalId, synthetic)
        val intent = (
            intents.find(key) ?: intents.reserve(
                key,
                BillingFeeIntent(fingerprint, clock.today(), pocket.glAccountId, income.glAccountId, original.id),
            )
            ).requireFingerprint(fingerprint)
        val amount = pocket.amount.amount
        val currency = pocket.amount.currency.code
        val lines = listOf(
            line(intent.pocketGlId, JournalSide.CREDIT, amount, currency, pocket.subAccountId),
            line(intent.incomeGlId, JournalSide.DEBIT, amount, currency),
        )
        return post(key, intent, lines, synthetic, original.transactionId)
    }

    private fun isDedicatedCharge(entry: JournalEntry, synthetic: Boolean): Boolean {
        val origin = entry.origin ?: return false
        return entry.status == JournalStatus.POSTED &&
            entry.synthetic == synthetic &&
            entry.branchBookId == null &&
            origin.kind == JournalOriginKind.BILLING_FEE &&
            origin.authenticatedSubmitter == BILLING_PRINCIPAL &&
            origin.reversalOfTransactionId == null
    }

    private suspend fun post(
        key: String,
        intent: BillingFeeIntent,
        lines: List<JournalLineRequest>,
        synthetic: Boolean,
        reversedTransactionId: UUID? = null,
    ): JournalEntry {
        val transactionId = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        val command = PostJournalCommand(
            key,
            transactionId,
            intent.postingDate,
            intent.postingDate,
            if (reversedTransactionId == null) "Billing fee" else "Billing fee reversal",
            lines,
            UUID.nameUUIDFromBytes(BILLING_PRINCIPAL.toByteArray(Charsets.UTF_8)),
            synthetic = synthetic,
            origin = JournalOrigin(
                JournalOriginKind.BILLING_FEE,
                transactionId,
                BILLING_PRINCIPAL,
                reversalOfTransactionId = reversedTransactionId,
            ),
        )
        return ledger.postJournalWithOutcome(command).entry.also { entry ->
            checkConflict(matches(entry, command)) { "Journal key already belongs to a different posting" }
        }
    }

    private fun matches(entry: JournalEntry, command: PostJournalCommand): Boolean =
        entry.transactionId == command.transactionId &&
            entry.entryDate == command.entryDate &&
            entry.valueDate == command.valueDate &&
            entry.synthetic == command.synthetic &&
            entry.status == JournalStatus.POSTED &&
            entry.origin == command.origin &&
            entry.createdBy == command.postedBy &&
            entry.description == command.description &&
            entry.branchBookId == null &&
            entry.bookingAttribution == null &&
            entry.lines.size == command.lines.size &&
            entry.lines.zip(command.lines).all { (stored, requested) ->
                matchesLine(stored, requested)
            }

    private fun matchesLine(stored: JournalLine, requested: JournalLineRequest): Boolean =
        stored.glAccountId == requested.glAccountId &&
            stored.side == requested.side &&
            stored.amount == Money.of(requested.amount, requested.currencyCode) &&
            stored.baseAmount == Money.of(requested.baseAmount, requested.baseCurrencyCode) &&
            stored.fxRate == null &&
            stored.subAccountId == requested.subAccountId

    private fun requireBankAndKey(key: String, reversal: Boolean) {
        checkConflict(book.kind == LedgerBookKind.BANK) { "Billing fees require the bank ledger" }
        requireValid(
            KEY.matches(key) && key.startsWith("fee-reversal-") == reversal && key != "fee-reversal-",
        ) { "Invalid billing fee idempotency key" }
    }

    private fun BillingFeeIntent.requireFingerprint(expected: String): BillingFeeIntent {
        checkConflict(fingerprint == expected) { "Billing fee payload changed on replay" }
        return this
    }

    private fun line(gl: UUID, side: JournalSide, amount: BigDecimal, currency: String, pocket: UUID? = null) =
        JournalLineRequest(gl, side, amount, currency, null, amount, currency, pocket)

    private fun fingerprint(vararg fields: Any): String {
        val bytes = fields.joinToString("|").toByteArray(Charsets.UTF_8)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    companion object {
        const val BILLING_PRINCIPAL = "service-account-openbank-billing"
        private const val LEDGER_INTEGER_DIGITS = 14
        private val KEY = Regex("fee-[A-Za-z0-9._:-]{1,251}")
        private val DEPOSIT_CLASSES =
            setOf("CUSTOMER_DEPOSIT_DEMAND", "CUSTOMER_DEPOSIT_SAVINGS", "CUSTOMER_DEPOSIT_TERM")
    }
}
