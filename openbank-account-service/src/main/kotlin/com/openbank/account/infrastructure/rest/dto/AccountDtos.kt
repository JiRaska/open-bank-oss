// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest.dto

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.PocketStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class OpenAccountRequest(
    val partyId: UUID,
    val productId: UUID,
    val accountType: AccountType,
    val currencyCode: String,
    /** Legal name of the party — required for sanctions screening (ADR-0032 §C). */
    val legalName: String,
    /**
     * Terms version + document reference the account is opened under (#9044). REQUIRED for
     * TERM_DEPOSIT (enforced in the use case — a deposit without a terms record is a compliance
     * gap, not a nullable convenience), ignored semantic weight for other account types.
     */
    val termsVersion: String? = null,
    val termsUrl: String? = null,
    val termsEffectiveFrom: LocalDate? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val passportGrantId: UUID? = null,
)

data class CloseAccountRequest(val reason: String?)

data class FreezeAccountRequest(val reason: String)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AccountResponse(
    val id: UUID,
    val accountNumber: String,
    val accountType: AccountType,
    val partyId: UUID,
    val productId: UUID,
    val currencyCode: String,
    val status: AccountStatus,
    val openedAt: Instant,
    val closedAt: Instant?,
    /** Optional savings goal (ADR-0153) — all three null when no goal is set. */
    val goalName: String? = null,
    val goalTargetMinorUnits: Long? = null,
    val goalTargetDate: LocalDate? = null,
    /** Customer-chosen display label. Null means "use the account-type default name". */
    val nickname: String? = null,
    /** Terms version the account was opened under (#9044). Null = pre-V24 account. */
    val termsVersion: String? = null,
    val termsUrl: String? = null,
    val termsEffectiveFrom: LocalDate? = null,
    /** Published catalog revision the account was opened under (ADR-0341 D1). Absent = opened before V33. */
    val productRevision: ProductRevisionPinResponse? = null,
    val bookingContext: com.openbank.account.domain.model.AccountBookingContext? = null,
    /**
     * Whether money may leave or enter the account now (ADR-0374 D4). Payment rails read this
     * instead of interpreting [status] themselves. Restriction outages deny both directions and
     * report `ACCOUNT_RESTRICTION_UNKNOWN` rather than implying a permit.
     */
    val standing: AccountStandingResponse,
)

/**
 * `reason` retains the legacy account-state vocabulary. `restrictionReason` distinguishes a
 * durable restriction from an UNKNOWN projection without extending the legacy response enum.
 */
data class AccountStandingResponse(
    val mayDebit: Boolean,
    val mayCredit: Boolean,
    val reason: AccountStandingReason?,
    val restrictionReason: AccountRestrictionReason? = null,
)

enum class AccountStandingReason {
    ACCOUNT_PENDING_ACTIVATION,
    ACCOUNT_DORMANT,
    ACCOUNT_FROZEN,
    ACCOUNT_CLOSED,
}

enum class AccountRestrictionReason {
    ACCOUNT_RESTRICTED,
    ACCOUNT_RESTRICTION_UNKNOWN,
}

/** The pinned revision; `irRevisionHash`/`irVersion` are absent for a revision that carries no product IR. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ProductRevisionPinResponse(
    val offeringId: UUID,
    val productCode: String,
    val revisionId: UUID,
    val revisionNumber: Long,
    val contentHash: String? = null,
    val irRevisionHash: String? = null,
    val irVersion: Int? = null,
    val pinnedAt: Instant,
)

data class AddPocketRequest(val currencyCode: String)

/** PUT /{accountId}/goal body (ADR-0153). */
data class SavingsGoalRequest(val name: String, val targetMinorUnits: Long, val targetDate: LocalDate? = null)

/** PATCH /{accountId}/nickname body. Null/blank clears it. */
data class RenameAccountRequest(val nickname: String?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PocketResponse(
    val id: UUID,
    val accountId: UUID,
    val currencyCode: String,
    val isPrimary: Boolean,
    val status: PocketStatus,
    val openedAt: Instant,
    val closedAt: Instant?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PocketResolutionResponse(
    val outcome: String,
    val pocketCurrency: String? = null,
    val convertFrom: String? = null,
    val reason: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AccountBalanceResponse(
    val accountId: UUID,
    val availableBalance: BigDecimal,
    val currentBalance: BigDecimal,
    val reservedBalance: BigDecimal,
    val pendingBalance: BigDecimal,
    val currencyCode: String,
    val lastUpdatedAt: Instant,
)
