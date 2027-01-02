// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.integration

import com.openbank.interest.domain.model.DayCount
import com.openbank.interest.infrastructure.catalog.CatalogInterestEventResolution
import com.openbank.interest.infrastructure.catalog.CatalogInterestProfile
import com.openbank.interest.infrastructure.catalog.CatalogInterestSyncOutcome
import com.openbank.interest.infrastructure.catalog.CatalogInterestSyncRepository
import com.openbank.interest.infrastructure.client.CatalogEventClientResponse
import com.openbank.interest.shadow.ShadowFixtures
import io.quarkus.vertx.VertxContextSupport
import org.assertj.core.api.Assertions.assertThat
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** A catalog revision applied through the real sync, with its signed IR already in the local copy table. */
internal object SignedRevisionFixture {
    data class Published(val specification: UUID, val revisionId: UUID)

    /** Publishes a EUR 3 % catalog revision and gives it a signed local IR copy whose rate is [irRate]. */
    fun publish(sync: CatalogInterestSyncRepository, dataSource: DataSource, irRate: String): Published {
        val specification = UUID.randomUUID()
        val revisionId = UUID.randomUUID()
        val profile = CatalogInterestProfile(
            revisionId = revisionId, offeringId = UUID.randomUUID(), specificationId = specification,
            schemaId = "org.openbank.banking.deposit", schemaVersion = 2, contentHash = "c".repeat(64),
            currency = "EUR", annualRate = BigDecimal("0.030000000000000000"), dayCount = DayCount.ACT_365,
            effectiveFrom = LocalDate.of(2027, 1, 1), effectiveTo = null,
        )
        val event = CatalogEventClientResponse(
            id = UUID.randomUUID(),
            aggregateType = "catalog.revision",
            eventType = "com.openbank.catalog.revision_published",
            aggregateId = revisionId,
            occurredAt = OffsetDateTime.now(ZoneOffset.UTC),
        )
        val outcome = VertxContextSupport.subscribeAndAwait {
            sync.record(CatalogInterestEventResolution.applied(event, profile), "shadow-${UUID.randomUUID()}")
        }
        assertThat(outcome).isEqualTo(CatalogInterestSyncOutcome.APPLIED)

        val ir = ShadowFixtures.withRate(irRate).replace("\"CZK\"", "\"EUR\"")
        val identity = ShadowFixtures.identity(revisionId.toString(), ir)
        val sig = ShadowFixtures.signer.sign(identity)
        dataSource.connection.use { c ->
            c.prepareStatement(
                "INSERT INTO interest_product_revision_ir " +
                    "(revision_id, has_ir, revision_hash, ir_json, key_id, algorithm, signature, " +
                    "product_code, revision_number, ir_version, content_hash, fetched_at) " +
                    "VALUES (?, true, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())",
            ).use {
                it.setObject(1, revisionId)
                it.setString(2, identity.revisionHash)
                it.setString(3, ir)
                it.setString(4, sig.keyId)
                it.setString(5, sig.algorithm)
                it.setString(6, sig.signature)
                it.setString(7, identity.productCode)
                it.setLong(8, identity.revisionNumber)
                it.setInt(9, identity.irVersion)
                it.setString(10, "c".repeat(64))
                it.executeUpdate()
            }
        }
        return Published(specification, revisionId)
    }
}
