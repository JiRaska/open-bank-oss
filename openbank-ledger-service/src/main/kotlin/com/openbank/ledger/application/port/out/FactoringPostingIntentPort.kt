// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.application.port.out

import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalOrigin
import com.openbank.ledger.domain.model.JournalOriginKind
import com.openbank.ledger.domain.model.JournalStatus
import com.openbank.ledger.domain.model.checkConflict
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID

interface FactoringPostingIntentPort {
    suspend fun reserve(intent: FactoringPostingIntent): FactoringPostingIntent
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
            val lines = command.lines.map {
                listOf(
                    it.glAccountId,
                    it.side,
                    it.amount.stripTrailingZeros().toPlainString(),
                    it.currencyCode,
                    it.fxRate?.stripTrailingZeros()?.toPlainString(),
                    it.baseAmount.stripTrailingZeros().toPlainString(),
                    it.baseCurrencyCode,
                    it.subAccountId,
                )
            }
            return FactoringPostingIntent(
                command.idempotencyKey,
                command.transactionId,
                fingerprint(command.transactionId, command.description, command.postedBy, lines),
                command.entryDate,
            )
        }

        /** Require trustworthy historical origin and compare every booked financial fact. */
        fun from(key: String, entry: JournalEntry): FactoringPostingIntent {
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
                listOf(
                    it.glAccountId,
                    it.side,
                    it.amount.amount.stripTrailingZeros().toPlainString(),
                    it.amount.currency.code,
                    it.fxRate?.stripTrailingZeros()?.toPlainString(),
                    it.baseAmount.amount.stripTrailingZeros().toPlainString(),
                    it.baseAmount.currency.code,
                    it.subAccountId,
                )
            }
            return FactoringPostingIntent(
                key,
                entry.transactionId,
                fingerprint(entry.transactionId, entry.description, entry.createdBy, lines),
                entry.entryDate,
            )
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
