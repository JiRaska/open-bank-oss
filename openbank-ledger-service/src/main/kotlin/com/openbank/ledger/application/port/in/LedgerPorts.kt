// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.application.port.`in`

import com.openbank.ledger.domain.model.AccountCurrencyBalance
import com.openbank.ledger.domain.model.ControlAccountTieOut
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.LedgerScope
import com.openbank.ledger.domain.model.SubLedgerBalance
import com.openbank.ledger.domain.model.TrialBalance
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.persistence.outbox.OutboxMessage
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class PostJournalCommand(
    val idempotencyKey: String,
    val transactionId: UUID,
    val entryDate: LocalDate,
    val valueDate: LocalDate,
    val description: String?,
    val lines: List<JournalLineRequest>,
    val postedBy: UUID,
    /**
     * Trusted inbound synthetic taint (ADR-0252). Recorded on the journal entry itself as well as
     * on this posting's durable outbox events — the entry is what the regulatory aggregates read,
     * so a taint that reached only the event stream could not exclude anything (#8615).
     */
    val synthetic: Boolean = false,
    /**
     * Extra outbox rows to enqueue in the SAME transaction as this posting's own `JournalPosted`
     * + `AccountBookedChanged` rows (#1201 proposed fix 3) — for a caller whose own domain event
     * must inherit the journal post's atomicity guarantee instead of being published separately
     * after the fact, where a crash in the gap between the two would silently lose it. A function
     * of the posted [JournalEntry], not a fixed list: the entry's real `id` (assigned inside
     * [com.openbank.ledger.application.usecase.LedgerService.postJournal], never caller-supplied)
     * is very often exactly what the caller's own event needs as its `aggregateId`, and it isn't
     * known until the entry is built. See `FxRevaluationService.revalue` for the reference use.
     */
    val additionalOutboxMessages: (JournalEntry) -> List<OutboxMessage> = { emptyList() },
    val origin: com.openbank.ledger.domain.model.JournalOrigin? = null,
    val bookingAttribution: com.openbank.ledger.domain.model.JournalBookingAttribution? = null,
    val branchBookId: UUID? = null,
    /** Set only by the REST boundary after verifying the dedicated factoring client. */
    val factoringPosting: Boolean = false,
)

data class JournalLineRequest(
    val glAccountId: UUID,
    val side: JournalSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val fxRate: BigDecimal?,
    val baseAmount: BigDecimal,
    val baseCurrencyCode: String,
    /** Sub-ledger dimension; allowed only on deposit-control legs (ADR-0039 Phase B). */
    val subAccountId: UUID? = null,
)

data class ReverseJournalCommand(val journalId: UUID, val reason: String, val reversedBy: UUID)

data class GetJournalQuery(val journalId: UUID)
data class GetJournalsByTransactionQuery(val transactionId: UUID)
data class ListJournalsQuery(
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val limit: Int = 50,
    val afterCursor: String? = null,
)

/**
 * [scope] defaults to [LedgerScope.REAL_ONLY]: a caller that does not mention synthetic activity
 * gets the regulator-safe population, and widening it has to be asked for explicitly (ADR-0252).
 */
data class GetTrialBalanceQuery(val asOf: LocalDate, val scope: LedgerScope = LedgerScope.REAL_ONLY)

/**
 * Per-customer deposit-control sub-ledger balances as of a date (ADR-0039 Phase B). Optionally
 * filtered to a single customer account; used to tie the GL control account out against the
 * balance read-model at account granularity.
 */
data class GetSubLedgerBalancesQuery(val asOf: LocalDate, val subAccountId: UUID? = null)

/** A GL account's balance in one transaction currency as of a date (#11107). */
data class GetAccountCurrencyBalanceQuery(
    val code: String,
    val currency: String,
    val asOf: LocalDate,
    val scope: LedgerScope = LedgerScope.REAL_ONLY,
)

data class GetControlAccountTieOutQuery(val controlAccountId: UUID, val asOf: LocalDate)

/**
 * A posted journal plus whether THIS call created it or replayed an existing idempotency key (#10904).
 * Both answer with the same entry, so without the flag a caller cannot tell a posting from a no-op.
 */
data class PostJournalOutcome(val entry: JournalEntry, val replayed: Boolean)

interface LedgerUseCase {
    suspend fun postJournal(command: PostJournalCommand): JournalEntry

    /** [postJournal], also saying whether the idempotency key was already posted (#10904). */
    suspend fun postJournalWithOutcome(command: PostJournalCommand): PostJournalOutcome
    suspend fun reverseJournal(command: ReverseJournalCommand): JournalEntry
    suspend fun getJournal(query: GetJournalQuery): JournalEntry
    suspend fun getJournalsByTransaction(query: GetJournalsByTransactionQuery): List<JournalEntry>
    suspend fun listJournals(query: ListJournalsQuery): CursorPage<JournalEntry>
    suspend fun getTrialBalance(query: GetTrialBalanceQuery): TrialBalance
    suspend fun getSubLedgerBalances(query: GetSubLedgerBalancesQuery): List<SubLedgerBalance>
    suspend fun getAccountCurrencyBalance(query: GetAccountCurrencyBalanceQuery): AccountCurrencyBalance
    suspend fun getControlAccountTieOut(query: GetControlAccountTieOutQuery): List<ControlAccountTieOut>
}

/** Result of projecting one restriction snapshot into the posting fence (ADR-0397 D2). */
data class RestrictionProjection(val outcome: com.openbank.libs.restriction.RevisionOutcome, val accountRevision: Long)

/** The only production path that enrolls an account into the ledger posting fence. */
interface RestrictionProjectionUseCase {
    suspend fun project(restriction: com.openbank.libs.restriction.Restriction): RestrictionProjection
}
