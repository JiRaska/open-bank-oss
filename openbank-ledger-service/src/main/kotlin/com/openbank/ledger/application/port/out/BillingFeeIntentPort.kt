// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.application.port.out

import java.time.LocalDate
import java.util.UUID

data class BillingFeeIntent(
    val fingerprint: String,
    val postingDate: LocalDate,
    val pocketGlId: UUID,
    val incomeGlId: UUID,
    val originalJournalId: UUID? = null,
)

interface BillingFeeIntentPort {
    suspend fun find(key: String): BillingFeeIntent?
    suspend fun reserve(key: String, request: BillingFeeIntent): BillingFeeIntent
    suspend fun ownsCharge(journalId: UUID): Boolean

    /**
     * Moves a reversal intent from [from] to [to] and returns the intent as it then stands. It stays
     * unchanged when a journal exists for [key], when another caller already moved it, or when it
     * reserves a charge. Waits for a journal insert of the same intent that is in flight.
     */
    suspend fun moveReversal(key: String, from: LocalDate, to: LocalDate): BillingFeeIntent
}
