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

/**
 * The ledger's answer to revoking one transaction's forward-leg permit on one pocket: BOOKED (the
 * journal shows the posting), REVOKED (expired, unconsumed, now unclaimable), OPEN (still
 * claimable) or NONE (never issued and not booked).
 */
enum class LedgerPermitRevocation { BOOKED, REVOKED, OPEN, NONE }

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

/**
 * One active proceedings attaching the pocket. Remittance sums count every non-VOID remittance,
 * booked or not (unbooked ones are still held on the pocket).
 */
data class AttachmentState(
    val proceedingsId: UUID,
    val deliveredOn: LocalDate,
    val claimDueOn: LocalDate?,
    val legalForceNoticeOn: LocalDate?,
    val claim: BigDecimal,
    /** Remitted for these proceedings from every pocket. */
    val remittedTotal: BigDecimal,
    /** Remitted for these proceedings from THIS pocket. */
    val remittedHere: BigDecimal,
    val creditorAccountId: UUID?,
) {
    /** What the proceedings may still collect anywhere. */
    val outstanding: BigDecimal get() = (claim - remittedTotal).max(BigDecimal.ZERO)

    /** The claim this pocket answers for: the claim less what OTHER pockets already paid. */
    val claimOnPocket: BigDecimal get() = (claim - (remittedTotal - remittedHere)).max(BigDecimal.ZERO)
}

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

interface LegalProceedingsRepository {
    /**
     * [allowanceAmount] is called only when the debtor has no open allowance (s.304b(2)). CONFLICT
     * when an attached pocket is already attached for ANOTHER debtor: joint accounts are not
     * offered, and one debtor per pocket is what makes the per-debtor lock sufficient.
     */
    suspend fun applyProceedings(
        snapshot: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> com.openbank.balance.domain.legal.ProtectedAmount,
    ): ProceedingsOutcome

    suspend fun allowanceFor(accountId: UUID, currency: String): AllowanceCandidates?

    /** Open allowances whose amount was derived provisionally: (allowanceId, parameterDate, amount). */
    suspend fun openProvisional(): List<Triple<UUID, LocalDate, BigDecimal>>

    /** Raises a provisional allowance to [amount] (never lowers) and clears the flag. */
    suspend fun settleProvisional(allowanceId: UUID, amount: BigDecimal)
}

/** Outcome of the maker-checker release of a PERMITTED disbursement whose permit expired unused. */
enum class VoidOutcome { REQUESTED, VOIDED, NOT_ELIGIBLE, SAME_OPERATOR }

/**
 * The person asking for or approving a release: the [username] people read and the token [subject],
 * which stays the same when an account is renamed. A null subject identifies nobody.
 */
data class LegalOperator(val username: String, val subject: String?) {
    /** The same person when EITHER identifier matches. */
    fun matches(other: LegalOperator): Boolean =
        username == other.username || (subject != null && subject == other.subject)
}

/** A pending release: its [maker], and the username of who asked first when it had to be asked again. */
data class LegalReleaseRequest(val maker: LegalOperator, val supersededRequester: String?) {
    /** Whether [operator] asked for this release, now or first. */
    fun requestedBy(operator: LegalOperator): Boolean =
        maker.matches(operator) || supersededRequester == operator.username
}

/** The maker-checker release of a PERMITTED disbursement (ADR-0397). */
interface LegalReleaseRepository {
    /**
     * Maker: records [operator] on a PERMITTED disbursement whose permit window ended before [now].
     * A request stored without a subject cannot be approved, so it may be made once more.
     */
    suspend fun requestVoid(transactionId: UUID, operator: LegalOperator, now: java.time.Instant): VoidOutcome

    /** The pending release request, if any. */
    suspend fun voidRequest(transactionId: UUID): LegalReleaseRequest?

    /** Checker: PERMITTED -> VOID, only by an operator who never asked for it, both with a subject. */
    suspend fun approveVoid(transactionId: UUID, operator: LegalOperator, now: java.time.Instant): VoidOutcome
}

interface LegalFundsRepository {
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

    suspend fun find(transactionId: UUID): Disbursement?
}

/** Raised when a protected amount was derived from a provisional (unverified-date) parameter. */
fun interface ProvisionalParameterAlarm {
    fun raise(debtorPartyId: UUID, date: LocalDate, amount: BigDecimal)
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

    suspend fun revoke(accountId: UUID, currency: String, transactionId: UUID): LedgerPermitRevocation

    /** True when the ledger issued (or already holds) the identical permit. */
    suspend fun issue(request: PermitRequest): Boolean
}
