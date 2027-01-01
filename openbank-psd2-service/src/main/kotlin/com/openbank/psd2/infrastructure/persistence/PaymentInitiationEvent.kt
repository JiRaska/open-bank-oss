// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.persistence

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import java.util.UUID

/**
 * One step of a third-party payment, as audit-service keeps it (`openbank.psd2.payment.events`, #15016).
 * It names the order by its hash only: no payer, payee, account or amount.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PaymentInitiationEvent(
    val eventId: UUID,
    val eventType: String,
    val aggregateId: UUID,
    val actorId: String,
    val consentId: String?,
    val challengeId: UUID?,
    val railPaymentId: UUID?,
    val product: String,
    val instructionSha256: String,
    val occurredAt: String,
) {
    val schemaVersion: Int = 1
    val sourceService: String = "psd2-service"
    val aggregateType: String = "PAYMENT_INITIATION"
    val actorType: String = "TPP"

    companion object {
        fun of(initiation: Initiation, state: InitiationState, railPaymentId: UUID?, at: String) =
            PaymentInitiationEvent(
                eventId = Ids.newId(),
                eventType = typeOf(state),
                aggregateId = initiation.id,
                actorId = initiation.tppId,
                consentId = initiation.consentId,
                challengeId = initiation.challengeId,
                railPaymentId = railPaymentId,
                product = initiation.product.name,
                instructionSha256 = initiation.instruction.sha256(),
                occurredAt = at,
            )

        private fun typeOf(state: InitiationState) = when (state) {
            InitiationState.AWAITING_PSU -> "PSD2_PAYMENT_REQUESTED"
            InitiationState.APPROVED -> "PSD2_PAYMENT_APPROVED"
            InitiationState.SUBMITTED -> "PSD2_PAYMENT_SUBMITTED"
            InitiationState.REJECTED -> "PSD2_PAYMENT_REJECTED"
        }
    }
}
