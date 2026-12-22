// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.application.port.out

import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalOrigin
import com.openbank.ledger.domain.model.JournalOriginKind
import com.openbank.ledger.domain.model.JournalStatus
import com.openbank.ledger.domain.model.checkConflict
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID

interface FactoringPostingIntentPort {
    suspend fun reserve(intent: FactoringPostingIntent, newLineCount: Int? = null): FactoringPostingIntent
}

/** Stable ledger-owned facts. The posting date is a separate, fenced reservation. */
data class FactoringPostingIntent(
    val key: String,
    val transactionId: UUID,
    val fingerprint: String,
    val postingDate: LocalDate,
) {
    companion object {
        const val PREFIX = "factoring:"
        const val MAX_KEY_LENGTH = 255
        const val MAX_DESCRIPTION_LENGTH = 500 // journal_entries VARCHAR(500)
        const val PRINCIPAL = "service-account-openbank-factoring"
        fun isReserved(key: String) = key.startsWith(PREFIX)
        fun validKeyLength(key: String) = key.length in PREFIX.length + 1..MAX_KEY_LENGTH
        fun origin(transactionId: UUID) = JournalOrigin(JournalOriginKind.OTHER, transactionId, PRINCIPAL)

        fun from(command: PostJournalCommand): FactoringPostingIntent {
            checkConflict(command.factoringPosting && isReserved(command.idempotencyKey)) {
                "Factoring intent requires its authenticated client and a reserved key"
            }
            checkConflict(validKeyLength(command.idempotencyKey)) {
                "Factoring key must be within its reserved length limit"
            }
            validateText(command.idempotencyKey, command.description)
            checkConflict(command.transactionId == transactionFor(command.idempotencyKey)) {
                "Factoring journal does not match its transaction identity"
            }
            checkConflict(command.synthetic && command.origin == origin(command.transactionId)) {
                "Factoring journal does not match its authenticated origin"
            }
            checkConflict(
                command.entryDate == command.valueDate &&
                    command.branchBookId == null &&
                    command.bookingAttribution == null,
            ) { "Factoring journal does not match its accounting scope" }
            val lines = command.lines.map(FactoringLineFacts::facts)
            return FactoringPostingIntent(
                command.idempotencyKey,
                command.transactionId,
                fingerprint(command.transactionId, command.description, command.postedBy, lines),
                command.entryDate,
            )
        }

        /** Require trustworthy historical origin and compare every booked financial fact. */
        fun from(key: String, entry: JournalEntry): FactoringPostingIntent {
            validateText(key, entry.description)
            checkConflict(isReserved(key) && entry.transactionId == transactionFor(key)) {
                "Existing journal cannot prove its factoring transaction identity"
            }
            checkConflict(
                entry.status == JournalStatus.POSTED &&
                    entry.synthetic &&
                    entry.origin == origin(entry.transactionId),
            ) { "Existing journal cannot prove its factoring ownership" }
            checkConflict(
                entry.entryDate == entry.valueDate &&
                    entry.branchBookId == null &&
                    entry.bookingAttribution == null &&
                    entry.reversalOf == null,
            ) { "Existing journal cannot prove its factoring accounting scope" }
            val lines = entry.lines.sortedBy { it.sequence }.map {
                FactoringLineFacts.facts(
                    JournalLineRequest(
                        glAccountId = it.glAccountId,
                        side = it.side,
                        amount = it.amount.amount,
                        currencyCode = it.amount.currency.code,
                        fxRate = it.fxRate,
                        baseAmount = it.baseAmount.amount,
                        baseCurrencyCode = it.baseAmount.currency.code,
                        subAccountId = it.subAccountId,
                    ),
                )
            }
            return FactoringPostingIntent(
                key,
                entry.transactionId,
                fingerprint(entry.transactionId, entry.description, entry.createdBy, lines),
                entry.entryDate,
            )
        }

        /** The exact same bounded canonical values are fingerprinted and handed to the journal writer. */
        fun canonicalize(command: PostJournalCommand): PostJournalCommand =
            command.copy(lines = command.lines.map(FactoringLineFacts::canonicalize))

        private fun validateText(key: String, description: String?) {
            // String.toByteArray(UTF_8) otherwise silently replaces unpaired surrogates, making
            // different wire identities indistinguishable both to UUID derivation and the digest.
            require(Charsets.UTF_8.newEncoder().canEncode(key)) { "Factoring journal key contains invalid Unicode" }
            description?.let {
                require(Charsets.UTF_8.newEncoder().canEncode(it)) {
                    "Factoring journal description contains invalid Unicode"
                }
                require(Character.codePointCount(it, 0, it.length) <= MAX_DESCRIPTION_LENGTH) {
                    "Factoring journal description exceeds the ledger length limit"
                }
            }
        }

        private fun transactionFor(key: String) = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))

        private fun fingerprint(
            transactionId: UUID,
            description: String?,
            actor: UUID,
            lines: List<List<Any?>>,
        ): String {
            val facts = listOf(transactionId, description, actor, lines.size) + lines.flatten()
            val encoded = facts.joinToString("") { value ->
                value?.toString()?.let { "${it.length}:$it" } ?: "null:"
            }
            return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

/** Bounds and canonicalizes the exact line representation persisted by the ledger. */
private object FactoringLineFacts {
    private const val AMOUNT_INTEGER_DIGITS = 14 // journal_lines NUMERIC(20,6)
    private const val AMOUNT_FRACTION_DIGITS = 6
    private const val RATE_INTEGER_DIGITS = 10 // journal_lines NUMERIC(20,10)
    private const val RATE_FRACTION_DIGITS = 10

    fun canonicalize(line: JournalLineRequest): JournalLineRequest {
        val amount = canonicalMoney(line.amount, line.currencyCode)
        val base = canonicalMoney(line.baseAmount, line.baseCurrencyCode)
        return line.copy(
            amount = amount.amount,
            currencyCode = amount.currency.code,
            fxRate = canonicalRate(line.fxRate),
            baseAmount = base.amount,
            baseCurrencyCode = base.currency.code,
        )
    }

    private fun canonicalMoney(amount: BigDecimal, code: String): Money {
        require(CurrencyCode.isCanonical(code)) {
            "Factoring journal currency must use canonical uppercase ISO 4217"
        }
        // Money checks precision/scale before any expansion, and never rounds on construction.
        val money = Money.of(amount, code)
        require(money.isPositive()) { "Factoring journal amounts must be positive" }
        require(
            money.amount.precision().toLong() - money.amount.scale().toLong() <= AMOUNT_INTEGER_DIGITS &&
                money.amount.scale() <= AMOUNT_FRACTION_DIGITS,
        ) { "Factoring journal amount exceeds ledger column precision" }
        return money
    }

    private fun canonicalRate(rate: BigDecimal?): BigDecimal? {
        if (rate == null) return null
        require(
            rate.scale() <= Money.MAX_INPUT_SCALE &&
                rate.precision().toLong() - rate.scale().toLong() <= RATE_INTEGER_DIGITS,
        ) { "Factoring journal FX rate exceeds ledger column precision" }
        val normalized = rate.stripTrailingZeros()
        require(normalized.signum() > 0 && normalized.scale() <= RATE_FRACTION_DIGITS) {
            "Factoring journal FX rate must be positive and fit ledger scale without rounding"
        }
        return normalized
    }

    fun facts(line: JournalLineRequest): List<Any?> {
        val canonical = canonicalize(line)
        return listOf(
            canonical.glAccountId,
            canonical.side,
            canonical.amount.stripTrailingZeros().toPlainString(),
            canonical.currencyCode,
            canonical.fxRate?.toPlainString(),
            canonical.baseAmount.stripTrailingZeros().toPlainString(),
            canonical.baseCurrencyCode,
            canonical.subAccountId,
        )
    }
}
