// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.party.application.port.out.TaxIdBackfillProgress
import com.openbank.party.application.port.out.TaxIdBackfillRepository
import com.openbank.party.application.port.out.TaxIdBackfillRow
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import java.time.Instant

@ApplicationScoped
class TaxIdBackfillRepositoryImpl :
    TaxIdBackfillRepository,
    PanacheRepository<PartyEntity> {

    override suspend fun nextUnverified(afterRowId: Long, limit: Int): List<TaxIdBackfillRow> = Panache.withSession {
        find("taxId is not null and taxIdVerifiedAt is null and id > ?1 order by id", afterRowId)
            .page(0, limit).list()
    }.awaitSuspending().map { TaxIdBackfillRow(checkNotNull(it.id), it.partyId, it.storedTaxId()) }

    // Re-read under the row lock and compared in full: an erasure that ran since the batch was read has
    // cleared the row, and writing the sealed value then would bring the identifier back.
    override suspend fun storeVerified(row: TaxIdBackfillRow, verified: StoredTaxId, at: Instant): Boolean =
        Panache.withTransaction {
            find("id", row.rowId).withLock(LockModeType.PESSIMISTIC_WRITE).firstResult().map { e ->
                if (e == null || e.storedTaxId() != row.stored) {
                    false
                } else {
                    e.taxIdCiphertext = verified.ciphertext
                    e.taxIdBlindIndex = verified.blindIndex
                    e.taxIdIndexKeyVersion = verified.indexKeyVersion
                    e.taxIdVerifiedAt = at
                    true
                }
            }
        }.awaitSuspending()

    override suspend fun progress(): TaxIdBackfillProgress = Panache.withSession {
        count("taxId is not null").flatMap { plaintext ->
            count("taxId is not null and taxIdVerifiedAt is null").map { TaxIdBackfillProgress(plaintext, it) }
        }
    }.awaitSuspending()

    private fun PartyEntity.storedTaxId() =
        StoredTaxId(taxId, taxIdCiphertext, taxIdBlindIndex, taxIdIndexKeyVersion)
}
