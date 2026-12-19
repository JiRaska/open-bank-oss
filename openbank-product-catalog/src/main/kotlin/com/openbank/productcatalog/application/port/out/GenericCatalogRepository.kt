// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application.port.out

import com.openbank.productcatalog.application.PublishSimulationEvidence
import com.openbank.productcatalog.domain.catalog.CatalogSchema
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionApproval
import com.openbank.productcatalog.domain.catalog.RevisionIrSignature
import com.openbank.productcatalog.domain.catalog.SchemaRef
import java.time.Instant
import java.util.UUID

@Suppress("TooManyFunctions")
interface GenericCatalogRepository {
    suspend fun registerSchema(schema: CatalogSchema)
    suspend fun findSchema(ref: SchemaRef): CatalogSchema?
    suspend fun listSchemas(): List<CatalogSchema>
    suspend fun createSpecification(specification: ProductSpecification, actorId: String): ProductSpecification
    suspend fun listSpecifications(): List<ProductSpecification>
    suspend fun findSpecification(id: UUID): ProductSpecification?
    suspend fun createOffering(offering: ProductOffering, actorId: String): ProductOffering
    suspend fun listOfferings(specificationId: UUID?): List<ProductOffering>

    /**
     * Offerings in [country] with any published or superseded revision declaring `capability` ==
     * [capability], ordered by code. A candidate set: the caller still checks the effective revision.
     * Selected in the database, so a stored offering that has nothing to do with the capability is
     * never mapped and cannot fail the read.
     */
    suspend fun listOfferingsDeclaring(capability: String, country: String): List<ProductOffering>
    suspend fun findOffering(id: UUID): ProductOffering?
    suspend fun createDraft(revision: ProductRevision, actorId: String): ProductRevision
    suspend fun listRevisions(offeringId: UUID): List<ProductRevision>
    suspend fun findRevision(id: UUID): ProductRevision?
    suspend fun updateDraft(revision: ProductRevision, actorId: String): ProductRevision
    suspend fun approveRevision(
        revisionId: UUID,
        expectedRevision: Long,
        role: String,
        issuer: String,
        subject: String,
        actorName: String,
        reason: String,
    ): RevisionApproval
    suspend fun revisionApprovals(revisionId: UUID): List<RevisionApproval>
    suspend fun publishDraft(
        revisionId: UUID,
        expectedRevision: Long,
        checkerId: String,
        reason: String,
        contentHash: String,
        at: Instant,
        /** ADR-0352 §4: present only for an IR-bearing revision published through `publish-ir`; stored as evidence. */
        irSignature: RevisionIrSignature? = null,
        /**
         * ADR-0352 §11.4 simulation gate evidence, recorded in the same transaction. The repository
         * refuses it as stale when the offering's effective published revision is no longer the
         * verdict's baseline.
         */
        simulation: PublishSimulationEvidence? = null,
    ): ProductRevision

    /** The simulation evidence recorded when [revisionId] was published, or null. */
    suspend fun findSimulationEvidence(revisionId: UUID): PublishSimulationEvidence?
    suspend fun findPublished(offeringId: UUID, effectiveAt: Instant): ProductRevision?

    /** The published revision of the offering the v1 banking product [productId] is mapped to (ADR-0341). */
    suspend fun findPublishedForLegacyProduct(productId: UUID, effectiveAt: Instant): ProductRevision?
}
