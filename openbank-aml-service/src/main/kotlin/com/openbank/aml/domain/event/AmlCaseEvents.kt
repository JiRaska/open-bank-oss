// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.aml.domain.event

import com.openbank.aml.domain.model.AmlCase
import com.openbank.aml.domain.model.AmlCaseStatus
import com.openbank.aml.domain.model.AmlRiskLevel
import com.openbank.aml.domain.model.CaseOrigin
import com.openbank.aml.domain.model.ScreeningType
import java.time.Instant
import java.util.UUID

data class AmlCaseCreatedEvent(
    val caseId: UUID,
    val idempotencyKey: String,
    /**
     * The party exactly as the case stores it. `null` only for a case stored with no party, which
     * only the held-payment intake writes; every other case publishes what it always did.
     */
    val partyId: UUID?,
    val accountId: UUID?,
    val transactionId: UUID?,
    val customerReference: String,
    val screeningType: ScreeningType,
    val riskLevel: AmlRiskLevel,
    val status: AmlCaseStatus,
    val alertCode: String,
    val matchedEntity: String?,
    val occurredAt: Instant,
    /** As on [AmlCaseStatusChangedEvent]: only for a case the held-payment intake opened, else off the wire. */
    val origin: String? = null,
)

data class AmlCaseStatusChangedEvent(
    val caseId: UUID,
    /** As on [AmlCaseCreatedEvent]: the stored party, `null` only when none is stored. */
    val partyId: UUID?,
    val previousStatus: AmlCaseStatus,
    val newStatus: AmlCaseStatus,
    val decisionReason: String?,
    val assignedAnalyst: String?,
    val decidedBy: String?,
    val occurredAt: Instant,
    // Additive (#4403): what a decision applies to. A consumer that acts on one kind of case, such
    // as a payment rail releasing a fraud hold, cannot otherwise tell which case or payment it is.
    val transactionId: UUID? = null,
    val alertCode: String? = null,
    // Additive (#4403): binds a decision to the case a rail opened, since alertCode and
    // transactionId are free text any case creator may set.
    val idempotencyKey: String? = null,
    // Additive (ADR-0374): set only for a case the held-payment intake opened, and left off the
    // wire otherwise, so every other case's event is unchanged.
    val origin: String? = null,
)

/** What a payment rail may rely on: null unless the held-payment intake opened this case. */
internal val AmlCase.holdIntakeOrigin: String?
    get() = origin?.takeIf { it == CaseOrigin.PAYMENT_HOLD_INTAKE }?.name

fun AmlCase.toCreatedEvent(now: Instant) = AmlCaseCreatedEvent(
    caseId = id,
    idempotencyKey = idempotencyKey,
    partyId = partyId,
    accountId = accountId,
    transactionId = transactionId,
    customerReference = customerReference,
    screeningType = screeningType,
    riskLevel = riskLevel,
    status = status,
    alertCode = alertCode,
    matchedEntity = matchedEntity,
    occurredAt = now,
    origin = holdIntakeOrigin,
)
