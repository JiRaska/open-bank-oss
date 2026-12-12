// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.fund

import com.openbank.pension.application.port.out.ContributionOrderOrigin
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Immutable instructions saved before any leg is sent to the register. */
data class FundOrderPlan(
    val operationKey: String,
    val contractId: UUID,
    val kind: String,
    val amount: BigDecimal,
    val currency: String,
    val legs: List<OrderRequestDto>,
    val orderKeys: List<String> = emptyList(),
    val contributionSnapshot: ContributionAllocationSnapshot? = null,
    val contributionProvenanceStatus: ContributionProvenanceStatus = ContributionProvenanceStatus.UNKNOWN,
) {
    fun requireRequest(contractId: UUID, kind: String, amount: BigDecimal, currency: String) {
        check(
            this.contractId == contractId &&
                this.kind == kind &&
                this.amount.compareTo(amount) == 0 &&
                this.currency == currency,
        ) {
            "fund operation key reused for a different request"
        }
    }

    fun requireContribution(origin: ContributionOrderOrigin) {
        check(contributionProvenanceStatus == ContributionProvenanceStatus.KNOWN) {
            "contribution retry has no persisted allocation provenance"
        }
        val saved = checkNotNull(contributionSnapshot) {
            "contribution retry has no persisted allocation provenance"
        }
        check(saved.origin == origin) { "fund operation key reused for a different contribution" }
    }
}

internal fun FundOrderPlan.requireLegacyContribution(expectedOperationKey: String) {
    check(contributionSnapshot == null && contributionProvenanceStatus == ContributionProvenanceStatus.UNKNOWN) {
        "legacy contribution provenance is not explicitly unknown"
    }
    check(kind == "SUBSCRIBE" && operationKey == expectedOperationKey) {
        "legacy contribution retry does not match the payment idempotency key"
    }
    check(orderKeys.isEmpty() || orderKeys.size == legs.size) {
        "legacy contribution has an incomplete persisted order-key set"
    }
}

enum class ContributionProvenanceStatus {
    KNOWN,
    UNKNOWN,
}

/** The exact contract election and fund strategy used to allocate one durable contribution. */
data class ContributionAllocationSnapshot(
    val origin: ContributionOrderOrigin,
    val providerEntityId: UUID,
    val jurisdictionPackVersion: Int,
    val decisionDate: LocalDate,
    val strategyCode: String,
    val strategyId: UUID,
    val strategyVersion: Int,
    val strategyEffectiveFrom: LocalDate,
    val strategyElectedAt: Instant,
    val targets: List<AllocationTargetDto>,
)

/** Contract-owned provenance selected on the contribution's business/value date. */
data class ContributionElectionContext(
    val providerEntityId: UUID,
    val jurisdictionPackVersion: Int,
    val strategyCode: String,
    val strategyEffectiveFrom: LocalDate,
    val strategyElectedAt: Instant,
)

interface FundOrderPlans {
    suspend fun find(operationKey: String): FundOrderPlan?

    /** The first complete plan wins; a concurrent caller must use the stored plan. */
    suspend fun saveIfAbsent(plan: FundOrderPlan): FundOrderPlan
}
