// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.port.out

import com.openbank.party.domain.model.StoredTaxId
import java.time.Instant
import java.util.UUID

/** Keyed protection of a party's tax id. Every failure throws; no method returns its input. */
interface TaxIdVault {
    /** False when no key service is configured; [seal] and [open] then throw. */
    val available: Boolean

    /** Encrypts [taxId], bound to [partyId]: the ciphertext does not open for another party. */
    suspend fun seal(partyId: UUID, taxId: String): String

    suspend fun open(partyId: UUID, ciphertext: String): String

    /** Blind index of a normalised identifier, or null when no key service is configured. */
    fun index(normalized: String): String?
}

/** One row of the backfill's work list. [rowId] is the resume cursor within a run. */
data class TaxIdBackfillRow(val rowId: Long, val partyId: UUID, val stored: StoredTaxId)

/** How far the plaintext-to-ciphertext move has got. [unverified] must be 0 before the plaintext may go. */
data class TaxIdBackfillProgress(val plaintext: Long, val unverified: Long)

interface TaxIdBackfillRepository {
    /** Rows that hold a plaintext without a verified ciphertext, by ascending row id after [afterRowId]. */
    suspend fun nextUnverified(afterRowId: Long, limit: Int): List<TaxIdBackfillRow>

    /**
     * Writes [verified] only if the row still holds exactly what [row] read. False means the row
     * changed meanwhile (an erasure, for one) and nothing was written.
     */
    suspend fun storeVerified(row: TaxIdBackfillRow, verified: StoredTaxId, at: Instant): Boolean

    suspend fun progress(): TaxIdBackfillProgress
}

interface TaxIdMetricsPort {
    /** A write kept the plaintext only, because the key service failed in DUAL mode. */
    fun sealFailed()

    /** A caller got 503 because a value could not be sealed or opened. */
    fun requestFailed(operation: TaxIdOperation, reason: TaxIdFailureReason)

    fun backfillRow(outcome: TaxIdBackfillOutcome)

    fun backfillProgress(progress: TaxIdBackfillProgress)
}

enum class TaxIdOperation { SEAL, OPEN }

/** [REJECTED]: the key service answered that the ciphertext does not open. [UNAVAILABLE]: it gave no verdict. */
enum class TaxIdFailureReason { REJECTED, UNAVAILABLE }

enum class TaxIdBackfillOutcome { VERIFIED, CHANGED_MEANWHILE, MISMATCH, FAILED }
