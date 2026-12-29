// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.usecase

import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Whether a third-party initiation already became a payment here (#15016). psd2-service asks after a
 * submission whose answer it never received, so that it repeats or refuses nothing that was accepted.
 */
@ApplicationScoped
class ThirdPartyPaymentLookup(private val payments: DomesticPaymentRepository) {
    suspend fun paymentOf(initiationId: UUID): UUID? =
        payments.findByIdempotencyKey("psd2-payment:$initiationId")?.takeIf { it.initiatedByPsd2 }?.id
}
