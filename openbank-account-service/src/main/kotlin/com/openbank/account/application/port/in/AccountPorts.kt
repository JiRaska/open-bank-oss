// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.`in`

import com.openbank.account.application.port.out.BalanceView
import com.openbank.account.domain.model.Account
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.CurrencyPocket
import com.openbank.account.domain.model.MissingPocketPolicy
import com.openbank.account.domain.model.PocketResolution
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.domain.money.CurrencyCode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

data class OpenAccountCommand(
    val idempotencyKey: String,
    /**
     * Fingerprint of the HTTP request this command came from (#10916), persisted with the
     * idempotency key so a replay can tell a retry from a key reused for a different opening
     * after the Redis record is gone. `null` for callers with no HTTP request (onboarding).
     */
    val requestHash: String? = null,
    val partyId: UUID,
    val productId: UUID,
    val accountType: AccountType,
    val currency: CurrencyCode,
    val requestedBy: UUID,
    /** Legal name for sanctions screening (ADR-0032 §C). Non-null enforced at compile time. */
    val legalName: String,
    /**
     * Initial lifecycle status. Defaults to ACTIVE for operator-opened accounts.
     * The onboarding path opens PENDING_ACTIVATION accounts that activate only once
     * the party clears KYC + AML (ADR-0267); a PENDING_ACTIVATION account is inert
     * (canDebit/canCredit both require ACTIVE).
     */
    val initialStatus: AccountStatus = AccountStatus.ACTIVE,
    /**
     * Terms version + document reference the account is opened under (#9044). The use case
     * REQUIRES a non-blank [termsVersion] for TERM_DEPOSIT; other account types may carry it
     * but are not required to.
     */
    val termsVersion: String? = null,
    val termsUrl: String? = null,
    val termsEffectiveFrom: LocalDate? = null,
    val passportGrantId: UUID? = null,
    /**
     * A pin the caller already resolved through the v2 catalog (ADR-0405 D6: the protected-account
     * opener). When set, opening records it as-is and does NOT consult the v1 product lookup, so
     * [productId] must equal its `offeringId`. Never mapped from a public request body.
     */
    val pinnedRevision: ProductRevisionPin? = null,
)

data class CloseAccountCommand(
    val accountId: UUID,
    val reason: String?,
    val requestedBy: UUID,
    val expectedVersion: Long? = null,
)

data class FreezeAccountCommand(
    val accountId: UUID,
    val reason: String,
    val requestedBy: UUID,
    val expectedVersion: Long? = null,
)

data class UnfreezeAccountCommand(
    val accountId: UUID,
    val reason: String,
    val requestedBy: UUID,
    val expectedVersion: Long? = null,
)

data class GetAccountQuery(val accountId: UUID)
data class GetAccountByIbanQuery(val iban: String)
data class ListAccountsQuery(val partyId: UUID, val limit: Int = 20, val afterCursor: String? = null)

/**
 * [partyId] non-null restricts the search to that party IN THE QUERY, so the page, `hasNextPage` and
 * the cursor are all derived from that party's rows only (customer-scoped callers). `null` = unscoped.
 */
data class SearchAccountsQuery(
    val query: String,
    val limit: Int = 20,
    val afterCursor: String? = null,
    val partyId: UUID? = null,
)

/**
 * Fleet-wide sweep over ACTIVE accounts, cursor-paginated (ADR-0143: the "list every billable
 * account" read port billing-service's cycle scheduler discovers its batch from).
 */
data class ListActiveAccountsQuery(val limit: Int = 100, val afterCursor: String? = null)

data class AddPocketCommand(val accountId: UUID, val currency: CurrencyCode, val requestedBy: UUID)
data class ClosePocketCommand(val accountId: UUID, val currency: CurrencyCode, val requestedBy: UUID)
data class ListPocketsQuery(val accountId: UUID)
data class ResolvePocketQuery(
    val accountId: UUID,
    val paymentCurrency: CurrencyCode,
    val policy: MissingPocketPolicy = MissingPocketPolicy.CONVERT_TO_PRIMARY,
)

/** Set or replace the account's savings goal (ADR-0153). [targetMinorUnits] must be positive. */
data class UpdateSavingsGoalCommand(
    val accountId: UUID,
    val name: String,
    val targetMinorUnits: Long,
    val targetDate: LocalDate?,
    val requestedBy: UUID,
)
data class ClearSavingsGoalCommand(val accountId: UUID, val requestedBy: UUID)

/** Set or clear the customer-chosen display label. Blank/null clears it. */
data class RenameAccountCommand(val accountId: UUID, val nickname: String?, val requestedBy: UUID)

interface AccountUseCase {
    suspend fun openAccount(command: OpenAccountCommand): Account

    /** Transition a PENDING_ACTIVATION account to ACTIVE (KYC + AML cleared, ADR-0267). */
    suspend fun activateAccount(accountId: UUID): Account
    suspend fun closeAccount(command: CloseAccountCommand): Account
    suspend fun freezeAccount(command: FreezeAccountCommand): Account
    suspend fun unfreezeAccount(command: UnfreezeAccountCommand): Account
    suspend fun getAccount(query: GetAccountQuery): Account
    suspend fun getAccountByIban(query: GetAccountByIbanQuery): Account
    suspend fun listAccounts(query: ListAccountsQuery): CursorPage<Account>
    suspend fun searchAccounts(query: SearchAccountsQuery): CursorPage<Account>

    /** All ACTIVE accounts, fleet-wide, keyset-paginated by id (ADR-0143 billing discovery). */
    suspend fun listActiveAccounts(query: ListActiveAccountsQuery): CursorPage<Account>
    suspend fun getBalance(accountId: UUID, currency: CurrencyCode? = null): BalanceView
    suspend fun addPocket(command: AddPocketCommand): CurrencyPocket
    suspend fun closePocket(command: ClosePocketCommand): CurrencyPocket
    suspend fun listPockets(query: ListPocketsQuery): List<CurrencyPocket>
    suspend fun resolvePocket(query: ResolvePocketQuery): PocketResolution
    suspend fun updateSavingsGoal(command: UpdateSavingsGoalCommand): Account
    suspend fun clearSavingsGoal(command: ClearSavingsGoalCommand): Account
    suspend fun renameAccount(command: RenameAccountCommand): Account
}

data class GrantAuthorizationCommand(
    val accountId: UUID,
    val partyId: UUID,
    val role: com.openbank.account.domain.model.AuthorizationRole,
    val dailyLimit: com.openbank.libs.domain.money.Money?,
    val transactionLimit: com.openbank.libs.domain.money.Money?,
    val validFrom: java.time.LocalDate,
    val validTo: java.time.LocalDate?,
    val grantedBy: UUID,
)

data class RevokeAuthorizationCommand(
    val accountId: UUID,
    val authorizationId: UUID,
    val revokedBy: UUID,
    val reason: String,
)

data class ListAuthorizationsQuery(val accountId: UUID)

/**
 * One ACCOUNT-scoped delegation grant, as the admission chain's authority step needs it
 * (ADR-0375 D1).
 *
 * Flat on purpose: this crosses a service boundary to a rail that must not learn the shape of
 * this service's projection. The grant id and grantor travel with it because an ALLOW has to name
 * the grant that permitted the debit — a grant is revocable, so nothing after the fact can
 * reconstruct which one was live.
 */
/**
 * The owner and the grants, read together (ADR-0375 D1).
 *
 * **Why one answer and not two calls.** The authority decision compares the actor with the account
 * OWNER before it looks at any grant, so owner and grants must come from ONE snapshot. A rail that
 * resolved the owner through a separate lookup could decide the OWNER short-circuit against a
 * different owner than the one its write-time proof later compares under the binding row lock —
 * two reads, two answers, and the window between them is invisible in both.
 *
 * [ownerPartyId] is null exactly when the account is unknown, which is also when [grants] is
 * empty: the pair stays indistinguishable from an account that exists and has no grant, so this is
 * still not an existence oracle.
 */
data class AccountDelegationFacts(val ownerPartyId: UUID?, val grants: List<AccountDelegationFact>)

data class AccountDelegationFact(
    val grantId: UUID,
    val grantorPartyId: UUID,
    val accountId: UUID,
    val granteePartyId: UUID,
    val capabilities: Set<String>,
    val active: Boolean,
    val validFrom: OffsetDateTime,
    val validTo: OffsetDateTime?,
)

interface AuthorizationUseCase {
    suspend fun grantAuthorization(
        command: GrantAuthorizationCommand,
    ): com.openbank.account.domain.model.AccountAuthorization
    suspend fun revokeAuthorization(
        command: RevokeAuthorizationCommand,
    ): com.openbank.account.domain.model.AccountAuthorization
    suspend fun listAuthorizations(
        query: ListAuthorizationsQuery,
    ): List<com.openbank.account.domain.model.AccountAuthorization>
    suspend fun isAuthorized(
        accountId: UUID,
        partyId: UUID,
        role: com.openbank.account.domain.model.AuthorizationRole,
    ): Boolean

    /**
     * Everyone who can act on an account right now, from BOTH stores the payment guard consults.
     *
     * Built for the account owner's transparency view. Returns an empty list for an unknown
     * account rather than throwing, so a caller cannot use it as an existence oracle.
     */
    suspend fun effectiveAccess(accountId: UUID): List<com.openbank.account.domain.model.AccountAccessEntry>

    /**
     * The grant facts a rail needs to decide [AdmissionStep.AUTHORITY] itself (ADR-0375 D1).
     *
     * **Why facts and not a verdict.** [authorizeDelegatedPayment] answers the whole question,
     * which is right for the edge pre-flight and wrong for the admission chain: the chain's
     * authority step is a pure function whose capability is an ARGUMENT, so a rail asking about
     * `ACCOUNT_INITIATE_PAYMENT` and a rail asking about a future capability must not both be
     * answered by a method that hard-codes `PAYMENT_ONLY`. Handing over the grants lets one pure
     * kernel serve every rail and keeps the capability at the call site, which is the defect
     * ADR-0375 D7 was opened for.
     *
     * **Ownership is applied here, not by the caller.** Only grants whose grantor actually owns
     * the account are returned, because a projection row keyed on (accountId, granteePartyId)
     * alone is authority in itself — see the KDoc on [DelegatedAccessGrant.grantorPartyId]. A
     * caller cannot re-derive that; it does not know the owner.
     *
     * **Scope, stated rather than implied.** ACCOUNT-scoped grants only, and grants only — the
     * legacy `account_authorizations` arm that [authorizeDelegatedPayment] still ORs in is NOT
     * represented. A party permitted solely by a legacy row is therefore absent from these facts.
     * That divergence is already instrumented by the dual-run disagreement counter rather than
     * being discovered later from a refusal.
     *
     * Returns an empty list for an unknown account, so it is not an existence oracle.
     */
    suspend fun delegationFacts(accountId: UUID, partyId: UUID): AccountDelegationFacts

    /**
     * Amount-aware variant for the payment path (ADR-0232 D3 / AC6): a delegated
     * PAYMENT_ONLY answer also checks the grant's per-transaction ceiling.
     */
    suspend fun isAuthorizedForAmount(
        accountId: UUID,
        partyId: UUID,
        role: com.openbank.account.domain.model.AuthorizationRole,
        amount: com.openbank.libs.domain.money.Money?,
    ): Boolean

    /**
     * The payment path's question, answered with the EVIDENCE and not just a boolean
     * (ADR-0232 D3/D5, #2990 AC9/AC10).
     *
     * [isAuthorizedForAmount] returns Boolean, which is enough to permit a debit and NOT
     * enough to record one: a delegated payment has to be auditable *as delegated*, which
     * needs the grant that permitted it and the grantor it was taken on behalf of. Both are
     * known at the moment of the decision and unrecoverable afterwards — the grant can be
     * revoked a second later and the projection row closed, at which point no later query
     * can reconstruct which grant was live when the money moved.
     *
     * Refusals are classified rather than collapsed to `false` so the audit trail can tell
     * "this party has no grant" from "this party has a grant and blew the ceiling" — the
     * second is a limit event a grantor should see, the first is closer to an access probe.
     */
    suspend fun authorizeDelegatedPayment(
        accountId: UUID,
        partyId: UUID,
        amount: com.openbank.libs.domain.money.Money?,
    ): DelegatedPaymentDecision
}

/**
 * Why the payment path was (or was not) allowed to debit the account (ADR-0232 D3/D5).
 *
 * OWNER and DELEGATED both authorise; they are distinct because only the second one has to
 * be written into the audit chain as an on-behalf-of action.
 */
enum class DelegatedPaymentOutcome {
    /** The initiating party owns the account — not a delegated action, nothing to record. */
    OWNER,

    /** A legacy `account_authorizations` row authorises the party. Amount limits on that table are
     *  NOT evaluated here (see [DelegatedPaymentDecision]); it is not a delegation grant. */
    LEGACY_AUTHORIZATION,

    /** An ACTIVE, in-window, owner-issued delegation grant authorises the party for this amount. */
    DELEGATED,

    /** No grant and no authorization row names this party on this account. */
    NO_GRANT,

    /** A grant names the party, but every candidate grant refuses this amount/currency. */
    LIMIT_EXCEEDED,

    /** The account does not exist. Reported separately so the caller does not turn a typo into a
     *  permission story; callers MUST still collapse it to the same opaque refusal on the wire. */
    ACCOUNT_NOT_FOUND,
}

/**
 * The decision plus the evidence needed to audit it (ADR-0232 D5).
 *
 * [delegationId] and [grantorPartyId] are populated ONLY for [DelegatedPaymentOutcome.DELEGATED];
 * for an owner they are meaningless and for a refusal they would leak the existence of a grant.
 */
data class DelegatedPaymentDecision(
    val outcome: DelegatedPaymentOutcome,
    /** The grant that permitted the debit; null unless [outcome] is DELEGATED. */
    val delegationId: UUID? = null,
    /** The account owner the debit is taken on behalf of; null unless [outcome] is DELEGATED. */
    val grantorPartyId: UUID? = null,
) {
    val authorized: Boolean
        get() = outcome == DelegatedPaymentOutcome.OWNER ||
            outcome == DelegatedPaymentOutcome.LEGACY_AUTHORIZATION ||
            outcome == DelegatedPaymentOutcome.DELEGATED
}

data class VerifyAccountOwnershipQuery(val iban: String, val partyId: UUID)

/** ADR-0335 D2: answer "does this party own this IBAN, and is it active" — and nothing more. */
interface VerifyAccountOwnershipUseCase {
    suspend fun verifyOwnership(query: VerifyAccountOwnershipQuery): com.openbank.account.domain.model.OwnershipVerdict
}
