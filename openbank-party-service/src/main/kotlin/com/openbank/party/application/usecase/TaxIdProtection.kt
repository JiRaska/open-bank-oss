// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.security.DecryptionRejectedException
import com.openbank.libs.security.FieldProtectionException
import com.openbank.party.application.port.out.TaxIdFailureReason
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdOperation
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.domain.model.TaxIdStorageMode
import org.jboss.logging.Logger
import java.util.UUID

/** Decides which forms of a tax id are written, and reads whichever form a row has (#16898). */
class TaxIdProtection(
    private val vault: TaxIdVault,
    private val mode: TaxIdStorageMode,
    private val metrics: TaxIdMetricsPort,
) {
    private val log = Logger.getLogger(TaxIdProtection::class.java)

    init {
        require(mode == TaxIdStorageMode.PLAINTEXT || vault.available) {
            "tax id storage mode $mode needs a configured key service"
        }
    }

    /**
     * In DUAL a key-service failure keeps the plaintext and is counted: the plaintext is written in
     * that mode anyway, and the backfill seals the row later. In ENCRYPTED it fails the write.
     */
    suspend fun forWrite(partyId: UUID, taxId: String?): StoredTaxId {
        if (taxId.isNullOrBlank()) return StoredTaxId.NONE
        return when (mode) {
            TaxIdStorageMode.PLAINTEXT -> StoredTaxId(plaintext = taxId)
            TaxIdStorageMode.ENCRYPTED -> orUnavailable(TaxIdOperation.SEAL) { seal(partyId, taxId) }
            TaxIdStorageMode.DUAL -> try {
                seal(partyId, taxId).copy(plaintext = taxId)
            } catch (e: FieldProtectionException) {
                metrics.sealFailed()
                log.warnf("Tax id of party %s stored without a ciphertext: %s", partyId, e.message)
                StoredTaxId(plaintext = taxId)
            }
        }
    }

    /** The ciphertext wins. A ciphertext that does not open throws: a plaintext is never substituted for it. */
    suspend fun reveal(partyId: UUID, stored: StoredTaxId): String? =
        stored.ciphertext?.let { orUnavailable(TaxIdOperation.OPEN) { vault.open(partyId, it) } } ?: stored.plaintext

    fun searchIndex(normalized: String): String? = vault.index(StoredTaxId.normalize(normalized))

    suspend fun seal(partyId: UUID, taxId: String): StoredTaxId = StoredTaxId(
        ciphertext = vault.seal(partyId, taxId),
        blindIndex = vault.index(StoredTaxId.normalize(taxId)),
        indexKeyVersion = INDEX_KEY_VERSION,
    )

    /** 503 for the caller, and counted. The cause names the key, so it stays in the log. */
    private suspend fun <T> orUnavailable(operation: TaxIdOperation, block: suspend () -> T): T = try {
        block()
    } catch (e: DecryptionRejectedException) {
        throw unavailable(operation, TaxIdFailureReason.REJECTED, e)
    } catch (e: FieldProtectionException) {
        throw unavailable(operation, TaxIdFailureReason.UNAVAILABLE, e)
    }

    private fun unavailable(
        operation: TaxIdOperation,
        reason: TaxIdFailureReason,
        cause: FieldProtectionException,
    ): Unavailable {
        metrics.requestFailed(operation, reason)
        return Unavailable(
            "A protected field is temporarily unavailable",
            internalDetail = cause.message,
            cause = cause,
        )
    }

    companion object {
        const val INDEX_KEY_VERSION = 1
    }
}
