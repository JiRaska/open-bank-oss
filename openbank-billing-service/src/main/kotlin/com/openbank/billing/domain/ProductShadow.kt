// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.domain

import java.math.BigDecimal
import java.time.Instant

/** Authoritative catalog identity frozen with the assessment, independently of the worker copy. */
data class ShadowRevisionIdentity(
    val productCode: String,
    val revisionId: String,
    val revisionNumber: Long,
    val irVersion: Int,
    val revisionHash: String,
)

/** One fee as the legacy path decided it: what the shadow comparator holds the product IR to. */
data class ShadowLegacyFee(val feeId: String, val chargedAmount: BigDecimal, val waived: Boolean)

/**
 * Everything the product IR needs to re-decide an assessment, captured at assessment time and
 * committed in the same transaction (ADR-0352 §6: the legacy decision is published to an outbox and
 * compared OFF the posting path). The inputs are frozen here because the account's balance and
 * turnover move; re-reading them later would compare the IR against a different account.
 */
data class ProductShadowInput(
    val cycleId: String,
    val accountId: String,
    val currency: String,
    val productRevisionId: String,
    val balance: BigDecimal?,
    val monthlyTurnover: BigDecimal?,
    val aggregatePocketBalance: BigDecimal?,
    val segment: String?,
    val legacyFees: List<ShadowLegacyFee>,
    /** Null on pre-migration rows: unknown, never reconstructed from worker time. */
    val evaluatedAt: Instant? = null,
    val evaluationZone: String? = null,
    val openedAt: Instant? = null,
    /** Actual invocation provenance; not inferred from an arbitrary cycle-id string. */
    val scheduledCadence: String? = null,
    /** Actual fired IR tag, when supplied by a schedule-aware caller; never guessed from cadence. */
    val scheduledTrigger: String? = null,
    /** Unknown on historical inputs; never reconstructed from the later worker copy. */
    val expectedRevision: ShadowRevisionIdentity? = null,
    /**
     * The balance read failed at assessment time (an outage, not an absent record). Decision-path only:
     * not persisted, because a committed shadow row exists only for an assessment that was decided.
     */
    val balanceUnavailable: Boolean = false,
    /**
     * The terms read at assessment time showed the pinned revision has no IR (unmigrated product). Only
     * this makes a no-IR answer final; decision-path only, not persisted (old rows stay INPUT_UNKNOWN).
     */
    val pinnedWithoutIr: Boolean = false,
)
