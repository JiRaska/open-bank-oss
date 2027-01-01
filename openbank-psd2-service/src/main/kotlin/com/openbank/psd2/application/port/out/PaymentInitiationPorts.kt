// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.port.out

import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import java.util.UUID

/** Durable record of what third parties initiated, and the lock under which each payment advances. */
interface PaymentInitiationStore {
    suspend fun findByRequest(tppId: String, product: PaymentProduct, requestId: String): Initiation?

    /**
     * Adds it, or returns the one that already holds the same TPP, product and request id. `null` when this
     * TPP has already asked this payer for too many payments in 24 hours that they did not approve.
     */
    suspend fun addOrGet(initiation: Initiation): Initiation?

    suspend fun find(id: UUID): Initiation?

    /** Keeps the first challenge attached and returns it, so simultaneous requests name the same one. */
    suspend fun attachChallenge(id: UUID, challengeId: UUID): UUID

    /** Takes an unfinished initiation for a short time, or returns `null` when it is finished or taken. */
    suspend fun claim(id: UUID): ClaimedInitiation?

    /** Records progress. Fails when the claim has lapsed, so a late worker cannot overwrite a newer result. */
    suspend fun advance(claim: ClaimedInitiation, state: InitiationState, railPaymentId: UUID? = null)

    /** Records that the order is about to be sent. Fails when the claim has lapsed, so nothing is sent then. */
    suspend fun sending(claim: ClaimedInitiation)

    suspend fun release(claim: ClaimedInitiation)

    /** Payments the PSU was asked about, or approved, that have no result yet; longest untouched first. */
    suspend fun unfinished(limit: Int): List<UUID>
}

class ClaimedInitiation(val initiation: Initiation, val token: UUID)

sealed interface RailAnswer {
    data class Accepted(val paymentId: UUID) : RailAnswer

    /** The rail read the order and refused it. Every other failure is an exception: the outcome is unknown. */
    data object Refused : RailAnswer
}

/** The payment services that move the money: domestic, SEPA and SEPA instant. */
interface PaymentRails {
    /** Repeating it for the same initiation returns the same payment: the key is derived from the id. */
    suspend fun submit(initiation: Initiation): RailAnswer

    /**
     * The payment an earlier [submit] created, or `null` when the service says that it holds none. An
     * attempt still under way can create one after a `null`.
     */
    suspend fun find(initiation: Initiation): UUID?

    suspend fun status(product: PaymentProduct, railPaymentId: UUID): PaymentStatus
}

interface PayerDirectory {
    /** `null` when the party is unknown or not active, and so cannot pay. */
    suspend fun nameOf(partyId: String): String?
}
