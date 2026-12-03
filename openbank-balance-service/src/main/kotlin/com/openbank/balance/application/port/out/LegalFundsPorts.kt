// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.port.out

import com.openbank.balance.domain.legal.ProtectedAllowance
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A complete, revisioned snapshot of one set of proceedings, as the legal-process owner sends it. */
data class ProceedingsSnapshot(
    val proceedingsId: UUID,
    val revision: Long,
    val debtorPartyId: UUID,
    val currency: String,
    val deliveredOn: LocalDate,
    val claimAmount: BigDecimal,
    val claimDueOn: LocalDate?,
    val legalForceNoticeOn: LocalDate?,
    val ended: Boolean,
    /** The only account a remittance may credit; null until the owner records it. */
    val creditorAccountId: UUID?,
    /** Attached accounts; a later revision may add accounts, never remove one (ending does). */
    val accountIds: Set<UUID>,
)

enum class ProceedingsOutcome { APPLIED, STALE, CONFLICT }

enum class DisbursementKind { DEBTOR, REMITTANCE }

enum class DisbursementStatus { RESERVING, HELD, PERMITTED, VOID }

data class Disbursement(
    val transactionId: UUID,
    val kind: DisbursementKind,
    val accountId: UUID,
    val currency: String,
    val amount: BigDecimal,
    val allowanceId: UUID?,
    val fromAllowance: BigDecimal,
    val proceedingsId: UUID?,
    val reservationRef: UUID,
    val status: DisbursementStatus,
    /** SHA-256 of the canonical posting the permit is bound to. */
    val postingSha256: String,
    /** The canonical posting [postingSha256] is computed over. */
    val postingCanonical: String,
    /** The authenticated principal that requested it. */
    val actor: String,
)

/** One active proceedings attaching the pocket, with what it may still collect. */
data class AttachmentState(
    val proceedingsId: UUID,
    val deliveredOn: LocalDate,
    val claimDueOn: LocalDate?,
    val legalForceNoticeOn: LocalDate?,
    val outstanding: BigDecimal,
    val creditorAccountId: UUID?,
)

/** Everything a disbursement decision reads, loaded under the debtor's lock. */
data class PocketLegalState(
    val accountId: UUID,
    val currency: String,
    val attachments: List<AttachmentState>,
    val allowance: ProtectedAllowance?,
    /** Σ RESERVING disbursements on the pocket: authorised, hold not placed yet. */
    val reserving: BigDecimal,
    val existing: Disbursement?,
)

sealed interface ReserveResult {
    data class Reserved(val disbursement: Disbursement) : ReserveResult

    data class Replayed(val disbursement: Disbursement) : ReserveResult

    data class Refused(val reason: String) : ReserveResult

    /** The balance moved since it was read; re-read and decide again. */
    data object Stale : ReserveResult
}

/** The allowance a pocket's debtor may draw on and the accounts it may be paid from. */
data class AllowanceCandidates(val allowance: ProtectedAllowance, val accounts: Set<UUID>)

interface LegalFundsRepository {
    /** [allowanceAmount] is called only when the debtor has no open allowance (s.304b(2)). */
    suspend fun applyProceedings(snapshot: ProceedingsSnapshot, allowanceAmount: (LocalDate) -> BigDecimal): ProceedingsOutcome

    suspend fun allowanceFor(accountId: UUID, currency: String): AllowanceCandidates?

    /**
     * Under the debtor's lock: checks the balance row is still at [balanceVersion], selects the
     * allowance account from [selection] if none is chosen yet, loads the pocket state, and inserts
     * what [decide] returns as RESERVING. A [transactionId] already recorded is replayed unchanged.
     */
    suspend fun reserve(
        accountId: UUID,
        currency: String,
        transactionId: UUID,
        balanceVersion: Long,
        selection: Map<UUID, BigDecimal>,
        decide: (PocketLegalState) -> Disbursement?,
        refusal: (PocketLegalState) -> String,
    ): ReserveResult

    /** [permitExpiresAt] is required exactly for PERMITTED. Never moves PERMITTED or VOID. */
    suspend fun advance(transactionId: UUID, status: DisbursementStatus, permitExpiresAt: java.time.Instant? = null)

    /**
     * HELD/PERMITTED disbursements whose permit window (or, with no permit, its creation plus
     * [permitTtlSeconds]) ended before [cutoff] while their hold was never released by a booking.
     */
    suspend fun overdueUnbooked(cutoff: java.time.Instant, permitTtlSeconds: Long): List<Disbursement>
}

/** What the ledger's restriction fence needs to admit one debit (ledger RestrictionPermitIssuer). */
data class PermitRequest(
    val accountId: UUID,
    val currency: String,
    val amount: BigDecimal,
    val transactionId: UUID,
    val accountRevision: Long,
    val verificationRef: UUID,
    val actorPartyId: UUID,
    val reservationRef: UUID,
    val expiresAt: Instant,
    /** The exact posting the permit is bound to, in the ledger's own POST /api/v1/journals shape. */
    val posting: Map<String, Any?>,
)

interface LedgerPermitPort {
    /** The ledger's current restriction revision of [accountId]; null when the account is not enrolled. */
    suspend fun accountRevision(accountId: UUID): Long?

    /** True when the ledger issued (or already holds) the identical permit. */
    suspend fun issue(request: PermitRequest): Boolean
}
