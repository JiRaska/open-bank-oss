// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.port.out

import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.domain.model.ObBalance
import com.openbank.psd2.domain.model.ObTransaction
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * An upstream could not give an authoritative answer: refused, timed out, answered an error, or sent
 * a body that cannot be read. Every adapter in this service raises THIS and nothing softer: an empty
 * account list, a `false` or a "pending" would each be a statement about the customer that nobody made.
 */
class UpstreamUnavailableException(val upstream: String, cause: Throwable? = null) :
    RuntimeException("$upstream gave no authoritative answer", cause)

/** An account as account-service describes it, reduced to what the AIS decisions and projection need. */
data class LinkedAccount(
    val id: UUID,
    val iban: String,
    val partyId: String,
    val currency: String,
    val accountType: String?,
    val nickname: String?,
    val open: Boolean,
    /**
     * Whether money may leave it now. Stricter than [open]: a frozen account is visible but does not pay.
     * `null` when account-service could not establish it, which stops a payment but not a read.
     */
    val debitable: Boolean? = null,
)

/** Outbound port to account-service. `null` means account-service answered that there is no such account. */
interface AccountServiceClient {
    suspend fun findByIban(iban: String): LinkedAccount?

    suspend fun findById(accountId: UUID): LinkedAccount?

    suspend fun getBalances(accountId: UUID): List<ObBalance>
}

/**
 * One window over an account's transaction history, newest first. A continuation carries [notAfter], the
 * initiation time of the last entry already delivered: anything newer arrived after the list was opened
 * or was delivered before, and is left out.
 */
data class TransactionWindow(
    val dateFrom: LocalDate?,
    val dateTo: LocalDate?,
    val bookingStatus: BookingStatus,
    val limit: Int,
    val offset: Int = 0,
    val notAfter: Instant? = null,
)

/**
 * [hasMore] is true when the upstream filled the window, so another one may follow; [oldest] is then the
 * initiation time of the last row read, where the next window has to start.
 */
data class TransactionSlice(val transactions: List<ObTransaction>, val hasMore: Boolean, val oldest: Instant? = null)

/** Outbound port to transaction-service's account history. */
interface TransactionHistoryClient {
    suspend fun getTransactions(accountId: UUID, window: TransactionWindow): TransactionSlice
}

/** A consent as consent-service holds it, reduced to what the XS2A decisions need. */
data class ConsentSnapshot(
    val consentId: String,
    val partyId: String,
    val granteeId: String,
    val granteeType: String,
    val status: String,
    val scopes: Set<String>,
    val accountIbans: List<String>,
    val validTo: OffsetDateTime,
)

/**
 * Outbound port to consent-service, backing the PSD2 consent (AIS) lifecycle: creation, status
 * lookup, per-resource validation enforced before every AISP read, and revocation.
 */
interface ConsentServiceClient {
    /** `null` means consent-service answered that there is no such consent. */
    suspend fun getConsent(consentId: String): ConsentSnapshot?

    /** Records the consent as PENDING_SCA and returns its id; the same request id returns the same consent. */
    suspend fun createConsent(consent: NewConsent): String

    suspend fun validateConsent(consentId: String, granteeId: String, scope: String, iban: String?): Boolean

    /**
     * Offers [challengeId] as the PSU's approval of this consent. consent-service decides whether it is one;
     * read the consent afterwards to learn the outcome.
     */
    suspend fun activateConsent(consentId: String, challengeId: UUID)

    suspend fun rejectConsent(consentId: String, reason: String)

    suspend fun revokeConsent(consent: ConsentSnapshot)
}

/** One AIS access a TPP makes to one resource of one consent. */
data class AisAccess(val consentId: UUID, val tppId: String, val resource: String, val psuPresent: Boolean)

/** One question about funds: does the account of this consent cover [amount]? */
data class FundsCheck(val consentId: UUID, val tppId: String, val amount: BigDecimal)

/**
 * The limits on questions about funds, per consent in 24 hours from its first question: a number of questions,
 * and a number of times "no" is said to a smaller amount than before. Each check and its count are one atomic
 * step. The amounts and answers are not kept; who asked and when is recorded like any other access.
 */
interface FundsCheckLedger {
    /** Counts the question before the balance is read. `false`: a limit is reached, do not read it. */
    suspend fun ask(check: FundsCheck): Boolean

    /**
     * Counts the answer before it is given. `false`: a limit was reached meanwhile, so give neither
     * "yes" nor "no".
     */
    suspend fun answer(check: FundsCheck, covered: Boolean): Boolean
}

/** What a transaction-list cursor is bound to: it opens for exactly this consent, TPP and account. */
data class AisPageOwner(val consentId: UUID, val tppId: String, val accountId: UUID)

/**
 * Where a transaction list continues. [expiresAt] belongs to the whole list: it is set once, when the
 * list is opened, and copied to every later page, so paging never extends it.
 */
data class AisPage(val owner: AisPageOwner, val window: TransactionWindow, val expiresAt: OffsetDateTime? = null)

/**
 * Durable record of AIS accesses. [tryRecord] is the access limit itself, so it counts and records in
 * ONE atomic step: two concurrent requests can never both take the last access of the day.
 */
interface AisAccessLedger {
    /**
     * Records the access and returns its id, or `null` when [limit] accesses of the same kind (PSU present
     * or not) already fall in the last 24 hours.
     */
    suspend fun tryRecord(access: AisAccess, limit: Int): UUID?

    /** Gives the access back after the read failed and nothing was disclosed. */
    suspend fun release(accessId: UUID)

    /**
     * Issues an opaque cursor for the continuation of a list that was already counted.
     * `expiresAt == null` opens a list.
     */
    suspend fun openPage(page: AisPage): UUID

    /**
     * Spends [cursor] and returns its page, or `null` when it is unknown, spent, expired, or issued to
     * another owner. Atomic: of any number of concurrent calls exactly one gets the page.
     */
    suspend fun claimPage(cursor: UUID, owner: AisPageOwner): AisPage?

    /** Puts a claimed page back, with its original expiry, after the read failed and nothing was disclosed. */
    suspend fun restorePage(cursor: UUID, page: AisPage)
}
