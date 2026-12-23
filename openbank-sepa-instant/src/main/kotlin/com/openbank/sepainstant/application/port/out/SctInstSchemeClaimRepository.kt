// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.application.port.out

import com.openbank.sepainstant.domain.model.SctInstPayment
import io.smallrye.mutiny.Uni
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Persistence of the scheme-dispatch claim (#19436). Kept off [SctInstPaymentRepository]
 * so that port stays within the function-count threshold.
 */
interface SctInstSchemeClaimRepository {

    /**
     * Insert a scheme-cleared payment with its dispatch claim. On an idempotency-key conflict
     * returns the row the winner already stored, so the unique key decides before anything is sent.
     */
    fun reserveForScheme(payment: SctInstPayment): Uni<SctInstPayment>

    /** Claim a cleared PENDING payment whose previous attempt proved nothing was sent. */
    fun claimSchemeDispatch(paymentId: UUID, dispatchedAt: OffsetDateTime): Uni<Boolean>

    /** Clear the claim only while the payment is still PENDING. */
    fun clearSchemeDispatch(paymentId: UUID): Uni<Void>
}
