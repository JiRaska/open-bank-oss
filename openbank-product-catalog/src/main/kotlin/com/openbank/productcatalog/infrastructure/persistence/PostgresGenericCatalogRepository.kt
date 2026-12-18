// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.application.CatalogForbiddenException
import com.openbank.productcatalog.application.CatalogPreconditionFailedException
import com.openbank.productcatalog.application.PublishSimulationEvidence
import com.openbank.productcatalog.application.port.out.GenericCatalogRepository
import com.openbank.productcatalog.application.requireApprovable
import com.openbank.productcatalog.application.requireVerifiedActor
import com.openbank.productcatalog.domain.catalog.CatalogChangeEvent
import com.openbank.productcatalog.domain.catalog.CatalogSchema
import com.openbank.productcatalog.domain.catalog.MarketContext
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionApproval
import com.openbank.productcatalog.domain.catalog.RevisionApprovalPolicy
import com.openbank.productcatalog.domain.catalog.RevisionIrSignature
import com.openbank.productcatalog.domain.catalog.RevisionState
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.catalogPrincipalKey
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.json.JsonObject
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.hibernate.LockMode
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Clock
import java.time.Instant
import java.util.UUID

@ApplicationScoped
@Suppress("TooManyFunctions")
class PostgresGenericCatalogRepository(
    private val sessions: Mutiny.SessionFactory,
    private val mapper: ObjectMapper,
    private val catalogJson: CatalogJson,
    private val clock: Clock,
    private val bankCompatibility: BankV1CompatibilityProjector,
    private val approvalBindings: ApprovalDigestBindings,
) : GenericCatalogRepository {
    override suspend fun registerSchema(schema: CatalogSchema) {
        sessions.withTransaction { session ->
            session.find(CatalogSchemaEntity::class.java, schema.ref.key()).flatMap { existing ->
                when {
                    existing == null -> session.persist(schema.toEntity())
                    existing.sha256 == schema.sha256 -> Uni.createFrom().voidItem()
                    else -> error(
                        "schema ${schema.ref} is already registered with a different hash",
                    )
                }
            }
        }.awaitSuspending()
    }

    override suspend fun findSchema(ref: SchemaRef): CatalogSchema? = sessions.withSession { session ->
        session.find(CatalogSchemaEntity::class.java, ref.key()).flatMap { schema ->
            if (schema == null) {
                Uni.createFrom().nullItem()
            } else {
                approvalPolicy(session, ref).map { policy -> schema.toDomain(policy) }
            }
        }
    }.awaitSuspending()

    override suspend fun listSchemas(): List<CatalogSchema> = sessions.withSession { session ->
        session.createQuery(
            "FROM CatalogSchemaEntity ORDER BY schemaId, schemaVersion",
            CatalogSchemaEntity::class.java,
        ).resultList.flatMap { rows ->
            session.createQuery("FROM SchemaApprovalPolicyEntity", SchemaApprovalPolicyEntity::class.java)
                .resultList
                .map { policies ->
                    val byRef = policies.associateBy({ "${it.schemaId}:${it.schemaVersion}" }, { it.toPolicy() })
                    rows.map { it.toDomain(byRef[it.key]) }
                }
        }
    }.awaitSuspending()

    private fun approvalPolicy(session: Mutiny.Session, ref: SchemaRef): Uni<RevisionApprovalPolicy?> =
        session.find(SchemaApprovalPolicyEntity::class.java, SchemaApprovalPolicyKey(ref.id, ref.version))
            .map { it?.toPolicy() }

    private fun SchemaApprovalPolicyEntity.toPolicy(): RevisionApprovalPolicy =
        mapper.readValue(policy.encode(), RevisionApprovalPolicy::class.java)

    override suspend fun createSpecification(
        specification: ProductSpecification,
        actorId: String,
    ): ProductSpecification = translatePersistenceConflict("specification code already exists") {
        sessions.withTransaction { session ->
            session.persist(specification.toEntity())
                .flatMap {
                    recordChange(session, "SPECIFICATION", specification.id, "SPECIFICATION_CREATED", actorId)
                }
                .map { specification }
        }.awaitSuspending()
    }

    override suspend fun findSpecification(id: UUID): ProductSpecification? = sessions.withSession { session ->
        session.find(CatalogSpecificationEntity::class.java, id)
    }.map { it?.toDomain() }.awaitSuspending()

    override suspend fun listSpecifications(): List<ProductSpecification> = sessions.withSession { session ->
        session.createQuery(
            "FROM CatalogSpecificationEntity ORDER BY code, id",
            CatalogSpecificationEntity::class.java,
        ).resultList
    }.map { rows -> rows.map { it.toDomain() } }.awaitSuspending()

    override suspend fun createOffering(offering: ProductOffering, actorId: String): ProductOffering =
        translatePersistenceConflict("offering code already exists") {
            sessions.withTransaction { session ->
                session.persist(offering.toEntity())
                    .flatMap { recordChange(session, "OFFERING", offering.id, "OFFERING_CREATED", actorId) }
                    .map { offering }
            }.awaitSuspending()
        }

    override suspend fun findOffering(id: UUID): ProductOffering? = sessions.withSession { session ->
        session.find(CatalogOfferingEntity::class.java, id)
    }.map { it?.toDomain() }.awaitSuspending()

    override suspend fun listOfferings(specificationId: UUID?): List<ProductOffering> =
        sessions.withSession { session ->
            val query = if (specificationId == null) {
                session.createQuery(
                    "FROM CatalogOfferingEntity ORDER BY code, id",
                    CatalogOfferingEntity::class.java,
                )
            } else {
                session.createQuery(
                    "FROM CatalogOfferingEntity WHERE specificationId = :specificationId ORDER BY code, id",
                    CatalogOfferingEntity::class.java,
                ).setParameter("specificationId", specificationId)
            }
            query.resultList
        }.map { rows -> rows.map { it.toDomain() } }.awaitSuspending()

    override suspend fun listOfferingsDeclaring(capability: String, country: String): List<ProductOffering> =
        sessions.withSession { session ->
            session.createNativeQuery(
                """
                SELECT o.* FROM catalog_offerings o
                WHERE o.market -> 'countries' @> to_jsonb(CAST(:country AS text))
                  AND EXISTS (
                    SELECT 1 FROM catalog_revisions r
                    WHERE r.offering_id = o.id
                      AND r.state IN ('PUBLISHED', 'SUPERSEDED')
                      AND r.content -> 'attributes' ->> 'capability' = :capability
                  )
                ORDER BY o.code, o.id
                """.trimIndent(),
                CatalogOfferingEntity::class.java,
            ).setParameter("country", country).setParameter("capability", capability).resultList
        }.map { rows -> rows.map { it.toDomain() } }.awaitSuspending()

    /**
     * An offering has at most one open draft (V11 `uq_catalog_revisions_single_draft`). The check
     * runs under the offering lock so a double-submitted create answers 409 instead of leaving two
     * drafts no reader can choose between; the unique index is the backstop for any other writer.
     */
    override suspend fun createDraft(revision: ProductRevision, actorId: String): ProductRevision =
        translatePersistenceConflict("offering ${revision.offeringId} already has an open draft") {
            sessions.withTransaction { session ->
                session.find(CatalogOfferingEntity::class.java, revision.offeringId, LockMode.PESSIMISTIC_WRITE)
                    .flatMap { offering ->
                        checkNotNull(offering) { "offering ${revision.offeringId} disappeared" }
                        session.createQuery(
                            "SELECT id FROM CatalogRevisionEntity WHERE offeringId = :id AND state = 'DRAFT'",
                            UUID::class.java,
                        ).setParameter("id", revision.offeringId).setMaxResults(1).resultList
                    }
                    .flatMap { openDrafts ->
                        openDrafts.firstOrNull()?.let { existing ->
                            throw CatalogConflictException(
                                "offering ${revision.offeringId} already has open draft $existing; " +
                                    "update or publish it instead of creating another",
                            )
                        }
                        session.createQuery(
                            "SELECT COALESCE(MAX(number), 0) FROM CatalogRevisionEntity WHERE offeringId = :id",
                            Long::class.javaObjectType,
                        ).setParameter("id", revision.offeringId).singleResult
                    }
                    .map { number -> revision.copy(number = number + 1) }
                    .flatMap { allocated ->
                        session.persist(allocated.toEntity())
                            .flatMap { persistRevisionChildren(session, allocated) }
                            .flatMap {
                                recordChange(session, "REVISION", allocated.id, "REVISION_DRAFTED", actorId)
                            }
                            .map { allocated }
                    }
            }.awaitSuspending()
        }

    override suspend fun findRevision(id: UUID): ProductRevision? = sessions.withSession { session ->
        session.find(CatalogRevisionEntity::class.java, id).flatMap {
            session.withIrSignature(it) { r -> r.toDomain() }
        }
    }.awaitSuspending()

    override suspend fun listRevisions(offeringId: UUID): List<ProductRevision> = sessions.withSession { session ->
        session.createQuery(
            "FROM CatalogRevisionEntity WHERE offeringId = :offeringId ORDER BY number DESC, id",
            CatalogRevisionEntity::class.java,
        ).setParameter("offeringId", offeringId).resultList
            .flatMap { rows -> session.withIrSignatures(rows) { r -> r.toDomain() } }
    }.awaitSuspending()

    override suspend fun updateDraft(revision: ProductRevision, actorId: String): ProductRevision =
        translateOptimisticFailure {
            sessions.withTransaction { session ->
                session.createQuery(
                    "FROM CatalogRevisionEntity WHERE id = :id AND revision = :revision",
                    CatalogRevisionEntity::class.java,
                ).setParameter("id", revision.id).setParameter("revision", revision.revision)
                    // Serialises with approveRevision, so no approval lands between recording and the lock move.
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList
                    .map {
                        it.firstOrNull()
                            ?: throw CatalogPreconditionFailedException("revision was modified concurrently")
                    }
                    .flatMap { entity ->
                        if (entity.state != RevisionState.DRAFT.name) {
                            throw CatalogConflictException("published revisions are immutable")
                        }
                        // Record unrecorded legacy approvals at the lock this write is about to move (#18049).
                        approvalBindings.recordUnrecordedLegacy(session, entity.toDomain()).flatMap {
                            entity.applyFrom(revision)
                            session.flush()
                        }
                            .flatMap { deleteRevisionChildren(session, revision.id) }
                            .flatMap { persistRevisionChildren(session, revision) }
                            .flatMap { recordChange(session, "REVISION", revision.id, "REVISION_UPDATED", actorId) }
                            .map { revision.copy(revision = revision.revision + 1) }
                    }
            }.awaitSuspending()
        }

    override suspend fun publishDraft(
        revisionId: UUID,
        expectedRevision: Long,
        checkerId: String,
        reason: String,
        contentHash: String,
        at: Instant,
        irSignature: RevisionIrSignature?,
        simulation: PublishSimulationEvidence?,
    ): ProductRevision = translateOptimisticFailure {
        sessions.withTransaction { session ->
            session.find(CatalogRevisionEntity::class.java, revisionId, LockMode.PESSIMISTIC_WRITE)
                .map {
                    it?.takeIf { row -> row.revision == expectedRevision }
                        ?: throw CatalogPreconditionFailedException("revision was modified concurrently")
                }
                .flatMap { draft ->
                    if (draft.state != RevisionState.DRAFT.name) {
                        throw CatalogConflictException("published revisions are immutable")
                    }
                    if (draft.makerId == checkerId) {
                        throw CatalogForbiddenException("maker cannot publish their own revision")
                    }
                    require(reason.isNotBlank()) { "publication reason must not be blank" }
                    requireSimulationEvidence(draft, simulation)
                    session.find(CatalogOfferingEntity::class.java, draft.offeringId, LockMode.PESSIMISTIC_WRITE)
                        .flatMap { offering ->
                            checkNotNull(offering) { "offering ${draft.offeringId} disappeared during publication" }
                            // Same instant as the verdict's baseline and as preparePublication's newStart.
                            session.requireCurrentBaseline(draft.offeringId, draft.effectiveFrom ?: at, simulation)
                        }.flatMap {
                            approvalPolicy(session, SchemaRef(draft.schemaId, draft.schemaVersion)).flatMap { policy ->
                                policy?.requireVerifiedActor(checkerId, "checker")
                                requireRoleApprovals(session, draft, policy).flatMap { approvedDigest ->
                                    preparePublication(session, draft, at, checkerId).map { approvedDigest }
                                }
                            }.flatMap { approvedDigest ->
                                if (approvedDigest != null) {
                                    // Freeze the digest the approvals actually bound (current or legacy, #18049).
                                    draft.approvalDigest = approvedDigest
                                    draft.approvedEffectiveTo = draft.effectiveTo
                                }
                                draft.state = RevisionState.PUBLISHED.name
                                draft.checkerId = checkerId
                                draft.reason = reason
                                draft.contentHash = contentHash
                                draft.updatedAt = at
                                session.persist(approval(draft, checkerId, reason, at))
                            }.flatMap {
                                session.persistIrSignature(draft.id, irSignature)
                            }.flatMap {
                                // A fresh id per publication: merge, never persist (an assigned @Id).
                                session.recordSimulationEvidence(simulation)
                            }.flatMap {
                                recordChange(session, "REVISION", draft.id, "REVISION_PUBLISHED", checkerId)
                            }.flatMap {
                                bankCompatibility.refreshLegacyProjection(session, draft, at)
                            }.map { draft.toDomain().copy(revision = draft.revision + 1, irSignature = irSignature) }
                        }
                }
        }.awaitSuspending()
    }

    override suspend fun approveRevision(
        revisionId: UUID,
        expectedRevision: Long,
        role: String,
        issuer: String,
        subject: String,
        actorName: String,
        reason: String,
    ): RevisionApproval = translatePersistenceConflict("approval already exists for this role and revision") {
        sessions.withTransaction { session ->
            session.find(CatalogRevisionEntity::class.java, revisionId, LockMode.PESSIMISTIC_WRITE)
                .map {
                    it?.takeIf { row -> row.revision == expectedRevision }
                        ?: throw CatalogPreconditionFailedException("revision was modified concurrently")
                }
                .flatMap { draft ->
                    approvalPolicy(session, SchemaRef(draft.schemaId, draft.schemaVersion)).map { policy ->
                        // Re-checked under the row lock: the service's checks ran on an unlocked read.
                        if (draft.state != RevisionState.DRAFT.name || policy?.role(role) == null) {
                            throw CatalogConflictException("only draft revisions accept declared role approvals")
                        }
                        policy.requireApprovable(draft.toDomain())
                        if (draft.makerId in setOf(subject, actorName, catalogPrincipalKey(issuer, subject))) {
                            throw CatalogForbiddenException("maker cannot approve their own revision")
                        }
                        draft
                    }
                }
                .flatMap { draft ->
                    approvalBindings.forUnsplitDraft(session, draft.toDomain()).flatMap { binding ->
                        approvalBindings.approvals(session, revisionId, listOf(binding.digest)).map { binding to it }
                    }
                }
                .flatMap { (binding, existing) ->
                    run {
                        if (existing.any { it.role == role }) {
                            throw CatalogConflictException("this role already approved the current revision")
                        }
                        if (existing.any { it.issuer == issuer && it.subject == subject }) {
                            throw CatalogForbiddenException("each approval role requires a different principal")
                        }
                        val approved = RevisionRoleApprovalEntity().apply {
                            id = Ids.newId()
                            this.revisionId = revisionId
                            this.role = role
                            this.issuer = issuer
                            this.subject = subject
                            this.digest = binding.digest
                            this.reason = reason
                            approvedAt = Instant.now(clock)
                        }
                        session.persist(approved).flatMap {
                            approvalBindings.recordLegacyLock(session, approved.id, binding.legacyLock)
                        }.flatMap {
                            recordChange(session, "REVISION", revisionId, "REVISION_ROLE_${role}_APPROVED", subject)
                        }.map { approved.toDomain() }
                    }
                }
        }.awaitSuspending()
    }

    override suspend fun revisionApprovals(revisionId: UUID): List<RevisionApproval> = sessions.withSession { session ->
        session.find(CatalogRevisionEntity::class.java, revisionId).flatMap { revision ->
            when {
                revision == null -> Uni.createFrom().item(emptyList())
                // A split draft lists every approval it holds, so none is invisible while approving is refused.
                revision.state == RevisionState.DRAFT.name -> approvalBindings.forDraft(session, revision.toDomain())
                    .flatMap { approvalBindings.approvals(session, revisionId, it.allDigests) }
                else -> approvalBindings.approvals(session, revisionId, listOfNotNull(revision.approvalDigest))
            }
        }
    }.map { rows -> rows.map { it.toDomain() } }.awaitSuspending()

    /**
     * Publication gate for a schema whose pack declared an approval policy: every declared role has
     * approved the exact current digest, each by a different principal, none by the maker.
     */
    private fun requireRoleApprovals(
        session: Mutiny.Session,
        draft: CatalogRevisionEntity,
        policy: RevisionApprovalPolicy?,
    ): Uni<String?> {
        val revision = draft.toDomain()
        // A split draft never publishes, whether or not its schema declares an approval policy.
        if (policy == null) return approvalBindings.forUnsplitDraft(session, revision).replaceWith(null as String?)
        policy.requireApprovable(revision)
        return approvalBindings.forUnsplitDraft(session, revision).flatMap { binding ->
            approvalBindings.approvals(session, draft.id, listOf(binding.digest)).map { rows ->
                val byRole = policy.roles.map { spec -> rows.singleOrNull { it.role == spec.code } }
                val complete = byRole.all { it != null }
                val principals = byRole.filterNotNull().map { it.issuer to it.subject }
                val distinct = principals.toSet().size == principals.size
                val makerExcluded = rows.none {
                    it.subject == draft.makerId || catalogPrincipalKey(it.issuer, it.subject) == draft.makerId
                }
                if (!complete || !distinct || !makerExcluded) {
                    throw CatalogConflictException(
                        "revision requires independent approvals by ${policy.roles.joinToString { it.code }}",
                    )
                }
                binding.digest
            }
        }
    }

    private fun RevisionRoleApprovalEntity.toDomain() = RevisionApproval(
        revisionId,
        role,
        issuer,
        subject,
        digest,
        reason,
        approvedAt,
    )

    override suspend fun findPublished(offeringId: UUID, effectiveAt: Instant): ProductRevision? =
        sessions.withSession { session ->
            session.createQuery(
                """FROM CatalogRevisionEntity r WHERE r.offeringId = :offeringId """ +
                    """AND r.state IN ('PUBLISHED', 'SUPERSEDED') """ +
                    """AND (r.effectiveFrom IS NULL OR r.effectiveFrom <= :at) """ +
                    """AND (r.effectiveTo IS NULL OR r.effectiveTo > :at) ORDER BY r.number DESC, r.id""",
                CatalogRevisionEntity::class.java,
            ).setParameter("offeringId", offeringId).setParameter("at", effectiveAt).resultList
                .flatMap { session.withIrSignature(it.firstOrNull()) { r -> r.toDomain() } }
        }.awaitSuspending()

    override suspend fun findSimulationEvidence(revisionId: UUID): PublishSimulationEvidence? =
        sessions.withSession { it.findSimulationEvidence(revisionId) }.awaitSuspending()

    override suspend fun findPublishedForLegacyProduct(productId: UUID, effectiveAt: Instant): ProductRevision? {
        val offeringId = sessions.withSession { session ->
            session.find(BankV1ProductMappingEntity::class.java, productId)
        }.awaitSuspending()?.defaultOfferingId ?: return null
        return findPublished(offeringId, effectiveAt)
    }

    private fun preparePublication(
        session: Mutiny.Session,
        draft: CatalogRevisionEntity,
        at: Instant,
        actorId: String,
    ): Uni<Void> = session.createQuery(
        "FROM CatalogRevisionEntity WHERE offeringId = :offeringId AND state IN ('PUBLISHED', 'SUPERSEDED')",
        CatalogRevisionEntity::class.java,
    ).setParameter("offeringId", draft.offeringId).resultList.flatMap { published ->
        val newStart = draft.effectiveFrom ?: at
        draft.effectiveFrom = newStart
        if (draft.effectiveTo != null && !draft.effectiveTo!!.isAfter(newStart)) {
            throw CatalogConflictException("published effectiveTo must be after its effectiveFrom")
        }
        val overlaps = published.filter { existing -> intervalsOverlap(existing, newStart, draft.effectiveTo) }
        val predecessors = overlaps.filter { (it.effectiveFrom ?: Instant.MIN).isBefore(newStart) }
        if (predecessors.size > 1 || overlaps.size != predecessors.size) {
            throw CatalogConflictException("published effective intervals must not overlap")
        }
        val previous = predecessors.singleOrNull()
        previous?.let {
            it.state = RevisionState.SUPERSEDED.name
            it.effectiveTo = newStart
            it.updatedAt = at
        }
        if (previous == null) {
            Uni.createFrom().voidItem()
        } else {
            recordChange(session, "REVISION", previous.id, "REVISION_SUPERSEDED", actorId)
        }
    }

    private fun intervalsOverlap(existing: CatalogRevisionEntity, newStart: Instant, newEnd: Instant?): Boolean {
        val existingStart = existing.effectiveFrom ?: Instant.MIN
        val existingEndsAfterNewStarts = existing.effectiveTo == null || existing.effectiveTo!!.isAfter(newStart)
        val newEndsAfterExistingStarts = newEnd == null || newEnd.isAfter(existingStart)
        return existingEndsAfterNewStarts && newEndsAfterExistingStarts
    }

    @Suppress("SpreadOperator")
    private fun persistRevisionChildren(session: Mutiny.Session, revision: ProductRevision): Uni<Void> {
        val prices = revision.content.prices.map { price ->
            CatalogPriceEntity().apply {
                id = Ids.newId()
                revisionId = revision.id
                code = price.code
                kind = price.kind.name
                value = price.value
                currency = price.currency
                unit = price.unit
                cadence = price.cadence.name
                taxTreatment = price.taxTreatment.name
                effectiveFrom = price.effectiveFrom
                effectiveTo = price.effectiveTo
                role = price.role?.name
            }
        }
        val relationships = revision.content.relationships.map { relationship ->
            CatalogRelationshipEntity().apply {
                id = Ids.newId()
                revisionId = revision.id
                targetOfferingId = relationship.targetOfferingId
                kind = relationship.kind.name
            }
        }
        return if (prices.isEmpty() && relationships.isEmpty()) {
            Uni.createFrom().voidItem()
        } else {
            session.persistAll(*(prices + relationships).toTypedArray())
        }
    }

    private fun deleteRevisionChildren(session: Mutiny.Session, revisionId: UUID): Uni<Void> =
        session.createMutationQuery("DELETE FROM CatalogPriceEntity WHERE revisionId = :revisionId")
            .setParameter("revisionId", revisionId).executeUpdate()
            .flatMap {
                session.createMutationQuery("DELETE FROM CatalogRelationshipEntity WHERE revisionId = :revisionId")
                    .setParameter("revisionId", revisionId).executeUpdate()
            }.replaceWithVoid()

    private fun recordChange(
        session: Mutiny.Session,
        aggregateType: String,
        aggregateId: UUID,
        action: String,
        actorId: String,
    ): Uni<Void> {
        val at = Instant.now(clock)
        val event = CatalogChangeEvent(
            eventId = Ids.newId(),
            aggregateType = aggregateType,
            aggregateId = aggregateId,
            eventType = "com.openbank.catalog.${action.lowercase()}",
            schemaVersion = 1,
            occurredAt = at,
            actorId = actorId,
        )
        val details = JsonObject(mapper.writeValueAsString(mapOf("action" to action)))
        val audit = CatalogAuditEntity().apply {
            id = Ids.newId()
            this.aggregateType = aggregateType
            this.aggregateId = aggregateId
            this.action = action
            this.actorId = actorId
            occurredAt = at
            this.details = details
        }
        val outbox = CatalogOutboxEntity().apply {
            id = event.eventId
            this.aggregateType = aggregateType
            this.aggregateId = aggregateId
            eventType = event.eventType
            schemaVersion = event.schemaVersion
            occurredAt = at
            payload = JsonObject(mapper.writeValueAsString(event))
            headers = eventHeaders(event)
            createdAt = at
        }
        return session.persistAll(audit, outbox)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> translateOptimisticFailure(block: suspend () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        val optimistic = generateSequence(failure) { it.cause }.any {
            it is jakarta.persistence.OptimisticLockException ||
                it.javaClass.simpleName in setOf("StaleStateException", "StaleObjectStateException")
        }
        if (optimistic) {
            throw CatalogPreconditionFailedException("revision was modified concurrently")
        }
        throw failure
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> translatePersistenceConflict(message: String, block: suspend () -> T): T = try {
        block()
    } catch (failure: RuntimeException) {
        if (PostgresConflicts.isUniqueViolation(failure)) throw CatalogConflictException(message)
        throw failure
    }

    private fun approval(
        revision: CatalogRevisionEntity,
        checkerId: String,
        reason: String,
        at: Instant,
    ): CatalogApprovalEntity = CatalogApprovalEntity().apply {
        id = Ids.newId()
        revisionId = revision.id
        makerId = revision.makerId
        this.checkerId = checkerId
        this.reason = reason
        approvedAt = at
    }

    private fun CatalogSchema.toEntity() = CatalogSchemaEntity().also {
        it.key = ref.key()
        it.schemaId = ref.id
        it.schemaVersion = ref.version
        it.document = JsonObject(catalogJson.toNode(document).toString())
        it.sha256 = sha256
        it.registeredAt = registeredAt
    }

    private fun CatalogSchemaEntity.toDomain(policy: RevisionApprovalPolicy?) = CatalogSchema(
        ref = SchemaRef(schemaId, schemaVersion),
        document = catalogJson.toObject(mapper.readTree(document.encode())),
        sha256 = sha256,
        registeredAt = registeredAt,
        approvalPolicy = policy,
    )

    private fun ProductSpecification.toEntity() = CatalogSpecificationEntity().also {
        it.id = id
        it.code = code
        it.schemaId = schemaRef.id
        it.schemaVersion = schemaRef.version
        it.createdAt = createdAt
        it.revision = revision
    }

    private fun CatalogSpecificationEntity.toDomain() = ProductSpecification(
        id = id,
        code = code,
        schemaRef = SchemaRef(schemaId, schemaVersion),
        createdAt = createdAt,
        revision = revision,
    )

    private fun ProductOffering.toEntity() = CatalogOfferingEntity().also {
        it.id = id
        it.specificationId = specificationId
        it.code = code
        it.market = JsonObject(mapper.writeValueAsString(market))
        it.revision = revision
    }

    private fun CatalogOfferingEntity.toDomain() = ProductOffering(
        id = id,
        specificationId = specificationId,
        code = code,
        market = mapper.readValue(market.encode(), MarketContext::class.java),
        revision = revision,
    )

    private fun ProductRevision.toEntity() = CatalogRevisionEntity().also { it.applyFrom(this) }

    private fun CatalogRevisionEntity.applyFrom(source: ProductRevision) {
        id = source.id
        offeringId = source.offeringId
        number = source.number
        schemaId = source.schemaRef.id
        schemaVersion = source.schemaRef.version
        state = source.state.name
        content = JsonObject(catalogJson.toContentNode(source.content).toString())
        effectiveFrom = source.effectiveFrom
        effectiveTo = source.effectiveTo
        makerId = source.makerId
        checkerId = source.checkerId
        reason = source.reason
        contentHash = source.contentHash
        approvalDigest = source.approvalDigest
        approvedEffectiveTo = source.approvedEffectiveTo
        createdAt = source.createdAt
        updatedAt = source.updatedAt
        revision = source.revision
    }

    private fun CatalogRevisionEntity.toDomain() = ProductRevision(
        id = id,
        offeringId = offeringId,
        number = number,
        schemaRef = SchemaRef(schemaId, schemaVersion),
        state = RevisionState.valueOf(state),
        content = catalogJson.toContent(mapper.readTree(content.encode())),
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        makerId = makerId,
        checkerId = checkerId,
        reason = reason,
        contentHash = contentHash,
        createdAt = createdAt,
        updatedAt = updatedAt,
        revision = revision,
        approvalDigest = approvalDigest,
        approvedEffectiveTo = approvedEffectiveTo,
    )

    private fun SchemaRef.key(): String = "$id:$version"

    private fun eventHeaders(event: CatalogChangeEvent): JsonObject = JsonObject(
        mapOf(
            "ce_specversion" to "1.0",
            "ce_id" to event.eventId.toString(),
            "ce_source" to "openbank-product-catalog",
            "ce_type" to event.eventType,
            "content-type" to "application/json",
        ),
    )
}
