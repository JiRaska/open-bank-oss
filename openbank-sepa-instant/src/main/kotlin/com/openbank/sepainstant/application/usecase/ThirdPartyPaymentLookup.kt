// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.application.usecase

import com.openbank.sepainstant.application.port.out.SctInstPaymentRepository
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** The Idempotency-Key namespace reserved to psd2-service, followed by the initiation id (#15016). */
const val THIRD_PARTY_KEY_PREFIX = "psd2-payment:"

/**
 * Whether a third-party initiation already became a payment here (#15016). psd2-service asks after a
 * submission whose answer it never received, so that it can find what was accepted.
 * No payment found is not final: that submission may still commit.
 */
@ApplicationScoped
class ThirdPartyPaymentLookup(private val payments: SctInstPaymentRepository) {
    fun paymentOf(initiationId: UUID): Uni<UUID?> =
        payments.findByIdempotencyKey("$THIRD_PARTY_KEY_PREFIX$initiationId").map { it?.paymentId }
}
