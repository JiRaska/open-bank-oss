// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.security.FieldProtectionException
import com.openbank.party.application.port.out.TaxIdBackfillOutcome
import com.openbank.party.application.port.out.TaxIdBackfillProgress
import com.openbank.party.application.port.out.TaxIdBackfillRepository
import com.openbank.party.application.port.out.TaxIdBackfillRow
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.domain.model.StoredTaxId
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.Clock
import java.util.UUID

/**
 * Seals every stored plaintext tax id and proves the result before marking the row (#16898).
 *
 * The work list is the data itself (a plaintext without `tax_id_verified_at`), so a run that stops
 * anywhere resumes with the remaining rows and a repeat run does nothing. A row that fails is counted
 * and skipped for the rest of THIS run, so one bad row cannot hold up the others; it stays on the
 * list. The plaintext is never removed here.
 */
@ApplicationScoped
class TaxIdBackfill(
    private val rows: TaxIdBackfillRepository,
    private val vault: TaxIdVault,
    private val protection: TaxIdProtection,
    private val metrics: TaxIdMetricsPort,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(TaxIdBackfill::class.java)

    suspend fun run(batchSize: Int, maxRows: Int): TaxIdBackfillProgress {
        requireRowBinding()
        var cursor = 0L
        var seen = 0
        while (seen < maxRows) {
            val batch = rows.nextUnverified(cursor, minOf(batchSize, maxRows - seen))
            if (batch.isEmpty()) break
            batch.forEach { metrics.backfillRow(process(it)) }
            cursor = batch.last().rowId
            seen += batch.size
        }
        return rows.progress().also {
            metrics.backfillProgress(it)
            log.infof("Tax id backfill: %d rows read, %d unverified remain", seen, it.unverified)
        }
    }

    private suspend fun process(row: TaxIdBackfillRow): TaxIdBackfillOutcome = try {
        val plaintext = checkNotNull(row.stored.plaintext) { "backfill row without a plaintext" }
        if (plaintext.isBlank()) return outcomeOf(rows.storeVerified(row, row.stored, clock.instant()))
        val sealed = if (row.stored.isSealed()) row.stored else protection.seal(row.partyId, plaintext)
        val opened = vault.open(row.partyId, checkNotNull(sealed.ciphertext))
        val expectedIndex = vault.index(StoredTaxId.normalize(plaintext))
        when {
            opened != plaintext || sealed.blindIndex != expectedIndex -> {
                log.errorf("Tax id of party %s: ciphertext or index does not match the plaintext", row.partyId)
                TaxIdBackfillOutcome.MISMATCH
            }
            else -> outcomeOf(rows.storeVerified(row, sealed.copy(plaintext = plaintext), clock.instant()))
        }
    } catch (e: FieldProtectionException) {
        log.warnf("Tax id of party %s not sealed: %s", row.partyId, e.message)
        TaxIdBackfillOutcome.FAILED
    }

    private fun outcomeOf(stored: Boolean) =
        if (stored) TaxIdBackfillOutcome.VERIFIED else TaxIdBackfillOutcome.CHANGED_MEANWHILE

    private fun StoredTaxId.isSealed() = ciphertext != null && blindIndex != null

    /**
     * Negative control before any row is written: a value sealed for one party must not open for
     * another. A key type that ignores associated data would pass every round trip and bind nothing.
     */
    private suspend fun requireRowBinding() {
        val probe = vault.seal(PROBE_PARTY, PROBE_VALUE)
        check(vault.open(PROBE_PARTY, probe) == PROBE_VALUE) { "the key service does not round-trip a value" }
        val openedElsewhere = try {
            vault.open(OTHER_PARTY, probe)
            true
        } catch (_: FieldProtectionException) {
            false
        }
        check(!openedElsewhere) { "the key does not bind a ciphertext to its party; backfill refused" }
    }

    private companion object {
        val PROBE_PARTY = UUID(0, 1)
        val OTHER_PARTY = UUID(0, 2)
        const val PROBE_VALUE = "row-binding-probe"
    }
}
