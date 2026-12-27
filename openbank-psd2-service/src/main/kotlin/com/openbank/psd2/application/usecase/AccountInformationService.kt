// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.AccountBalances
import com.openbank.psd2.application.port.`in`.AccountInformationUseCase
import com.openbank.psd2.application.port.`in`.GetAccountsQuery
import com.openbank.psd2.application.port.`in`.GetBalancesQuery
import com.openbank.psd2.application.port.`in`.GetTransactionsQuery
import com.openbank.psd2.application.port.`in`.TransactionPage
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.AisAccess
import com.openbank.psd2.application.port.out.AisAccessLedger
import com.openbank.psd2.application.port.out.AisPage
import com.openbank.psd2.application.port.out.AisPageOwner
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.TransactionHistoryClient
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.domain.model.ObAccount
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * AIS reads, limited to what the PSU consented to.
 *
 * Every read passes the same three gates, in this order, and discloses nothing until all have passed:
 *  1. the consent exists, was given to THIS TPP and is still in force;
 *  2. consent-service itself accepts the scope for the concrete account (never a local re-implementation
 *     of its rules), and the account belongs to the party that gave the consent;
 *  3. the access fits the limit of four a day without the PSU present (RTS (EU) 2018/389 Art. 36(5)(b)).
 *     PSU presence is the TPP's own statement, so those accesses are counted too, against a separate ceiling.
 *
 * A consent of another TPP, an unknown consent and an account outside the consent all give the same
 * answer, so the interface does not confirm what exists.
 */
@ApplicationScoped
class AccountInformationService(
    private val accounts: AccountServiceClient,
    private val history: TransactionHistoryClient,
    private val consents: ConsentServiceClient,
    private val accesses: AisAccessLedger,
    private val clock: Clock,
) : AccountInformationUseCase {

    override suspend fun getAccounts(query: GetAccountsQuery): List<ObAccount> {
        val consent = consents.requireOwnConsent(query.consentId, query.tppId, clock)
        requireScope(consent, ACCOUNTS_READ, null)
        return counted(consent, "accounts", query.psuPresent) {
            consent.accountIbans.distinct()
                .mapNotNull { accounts.findByIban(it) }
                .filter { it.open && it.partyId == consent.partyId }
                .map(::toObAccount)
        }
    }

    override suspend fun getBalances(query: GetBalancesQuery): AccountBalances {
        val consent = consents.requireOwnConsent(query.consentId, query.tppId, clock)
        val account = requireConsentedAccount(consent, BALANCES_READ, query.accountId)
        return counted(consent, "balances:${account.id}", query.psuPresent) {
            AccountBalances(account.iban, accounts.getBalances(account.id))
        }
    }

    override suspend fun getTransactions(query: GetTransactionsQuery): TransactionPage {
        val consent = consents.requireOwnConsent(query.consentId, query.tppId, clock)
        val account = requireConsentedAccount(consent, TRANSACTIONS_READ, query.accountId)
        val cursor = query.afterCursor
        // A continuation reads on from a list that was already counted, so it is not a new access. Its
        // window comes from the stored cursor, never from the request: otherwise a cursor would be a
        // free pass to a different date range.
        val owner = AisPageOwner(UUID.fromString(consent.consentId), consent.granteeId, account.id)
        if (cursor != null) return continued(account, owner, cursor)
        val first = AisPage(owner, firstWindow(query))
        return counted(consent, "transactions:${account.id}", query.psuPresent) { page(account, first) }
    }

    /** A cursor is spent by one read; only a read that failed, and so disclosed nothing, gives it back. */
    private suspend fun continued(account: LinkedAccount, owner: AisPageOwner, cursor: String): TransactionPage {
        val id = uuidOrNull(cursor) ?: throw unusableCursor()
        val claimed = accesses.claimPage(id, owner) ?: throw unusableCursor()
        return undoUnlessDelivered({ accesses.restorePage(id, claimed) }) { page(account, claimed) }
    }

    private suspend fun page(account: LinkedAccount, current: AisPage): TransactionPage {
        val window = current.window
        val slice = history.getTransactions(account.id, window)
        val next = if (slice.hasMore) {
            // The older of the two: a page made up only of newer rows must not move the mark forward.
            val mark = listOfNotNull(window.notAfter, slice.oldest).minOrNull()
            val following = window.copy(offset = window.offset + window.limit, notAfter = mark)
            accesses.openPage(current.copy(window = following)).toString()
        } else {
            null
        }
        return TransactionPage(
            iban = account.iban,
            booked = slice.transactions.filter { it.bookingStatus == BookingStatus.BOOKED.name },
            pending = slice.transactions.filter { it.bookingStatus == BookingStatus.PENDING.name },
            nextCursor = next,
        )
    }

    private fun firstWindow(query: GetTransactionsQuery): TransactionWindow {
        val from = query.dateFrom
        val to = query.dateTo
        val today = LocalDate.now(clock)
        val allowed = today.minusYears(MAX_YEARS_BACK)..today.plusYears(MAX_YEARS_AHEAD)
        val error = when {
            query.limit !in 1..MAX_PAGE_SIZE -> "limit must be between 1 and $MAX_PAGE_SIZE"
            from != null && to != null && to < from -> "dateTo must not be before dateFrom"
            listOfNotNull(from, to).any { it !in allowed } ->
                "dateFrom and dateTo must be between ${allowed.start} and ${allowed.endInclusive}"
            else -> null
        }
        if (error != null) throw Psd2RequestFormatException(error)
        return TransactionWindow(from, to, query.bookingStatus, query.limit)
    }

    private suspend fun requireConsentedAccount(
        consent: ConsentSnapshot,
        scope: String,
        accountId: String,
    ): LinkedAccount {
        val account = uuidOrNull(accountId)?.let { accounts.findById(it) }
            ?.takeIf { it.open && it.partyId == consent.partyId && it.iban in consent.accountIbans }
            ?: throw refused(scope)
        requireScope(consent, scope, account.iban)
        return account
    }

    private suspend fun requireScope(consent: ConsentSnapshot, scope: String, iban: String?) {
        if (!consents.validateConsent(consent.consentId, consent.granteeId, scope, iban)) throw refused(scope)
    }

    private suspend fun <T> counted(
        consent: ConsentSnapshot,
        resource: String,
        psuPresent: Boolean,
        read: suspend () -> T,
    ): T {
        val access = AisAccess(UUID.fromString(consent.consentId), consent.granteeId, resource, psuPresent)
        val limit = if (psuPresent) ATTENDED_ACCESSES_PER_DAY else UNATTENDED_ACCESSES_PER_DAY
        val accessId = accesses.tryRecord(access, limit) ?: throw AccessExceededException(limit)
        return undoUnlessDelivered({ accesses.release(accessId) }, read)
    }

    private companion object {
        const val ACCOUNTS_READ = "ACCOUNTS_READ"
        const val BALANCES_READ = "BALANCES_READ"
        const val TRANSACTIONS_READ = "TRANSACTIONS_READ"
        const val UNATTENDED_ACCESSES_PER_DAY = 4

        /** Our own abuse ceiling, far above what one person asks for; the RTS sets no number here. */
        const val ATTENDED_ACCESSES_PER_DAY = 100

        /** transaction-service caps a search page at this size. */
        const val MAX_PAGE_SIZE = 200

        const val MAX_YEARS_BACK = 10L

        /** Pending entries can carry a future date. */
        const val MAX_YEARS_AHEAD = 1L
    }
}

internal fun uuidOrNull(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

/** The consent if it was given to [tppId], whatever its state; the same refusal for unknown and foreign ones. */
internal suspend fun ConsentServiceClient.requireOwn(consentId: String, tppId: String): ConsentSnapshot =
    uuidOrNull(consentId)
        ?.let { getConsent(it.toString()) }
        ?.takeIf { it.granteeType == TPP_GRANTEE && it.granteeId == tppId }
        ?: throw ConsentUnauthorizedException("The consent is unknown")

/** [requireOwn], and the consent is in force now. */
internal suspend fun ConsentServiceClient.requireOwnConsent(
    consentId: String,
    tppId: String,
    clock: Clock,
): ConsentSnapshot {
    val consent = requireOwn(consentId, tppId)
    if (consent.status == "EXPIRED" || !consent.validTo.toInstant().isAfter(clock.instant())) {
        throw ConsentExpiredException()
    }
    if (consent.status != "ACTIVE") throw ConsentUnauthorizedException("The consent is not valid")
    return consent
}

private const val TPP_GRANTEE = "TPP"

private fun unusableCursor() = Psd2RequestFormatException("afterCursor is unknown, already used or has expired")

private fun refused(scope: String) = ConsentUnauthorizedException("The consent does not allow $scope")

/** Runs [undo] when [read] does not finish, also when the caller went away. */
internal suspend fun <T> undoUnlessDelivered(undo: suspend () -> Unit, read: suspend () -> T): T {
    var delivered = false
    try {
        return read().also { delivered = true }
    } finally {
        if (!delivered) withContext(NonCancellable) { runCatching { undo() } }
    }
}

private fun toObAccount(account: LinkedAccount) = ObAccount(
    resourceId = account.id.toString(),
    iban = account.iban,
    currency = account.currency,
    // Not held by account-service, and the consent does not cover it: absent, never guessed.
    ownerName = null,
    name = account.nickname,
    product = account.accountType,
    cashAccountType = when (account.accountType) {
        "CURRENT" -> "CACC"
        "SAVINGS" -> "SVGS"
        else -> null
    },
)
