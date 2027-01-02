// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.IrSignerPort
import com.openbank.libs.productrevision.IrSigningException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.productcatalog.application.port.out.GenericCatalogRepository
import com.openbank.productcatalog.application.port.out.LegalTermsPort
import com.openbank.productcatalog.domain.catalog.CatalogSchema
import com.openbank.productcatalog.domain.catalog.CatalogSchemaValidator
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.MarketContext
import com.openbank.productcatalog.domain.catalog.OfferingLegalTerms
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RelationshipKind
import com.openbank.productcatalog.domain.catalog.RevisionApproval
import com.openbank.productcatalog.domain.catalog.RevisionApprovalPolicy
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.RevisionIrSignature
import com.openbank.productcatalog.domain.catalog.RevisionState
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.SchemaValidationResult
import com.openbank.productcatalog.domain.catalog.SchemaViolation
import com.openbank.productcatalog.domain.catalog.catalogPrincipalKey
import com.openbank.productcatalog.domain.catalog.publishViolations
import com.openbank.productcatalog.domain.catalog.unboundCapabilityViolations
import com.openbank.productcatalog.domain.catalog.violations
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.infrastructure.catalog.toPlainTree
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

// #10911 phase 2: extends the libs-domain base so libs-runtime's ResourceNotFoundExceptionMapper
// handles the 404 with the same "CATALOG_NOT_FOUND" code the deleted local
// CatalogNotFoundExceptionMapper used. See ProductCatalogExceptionMapperEquivalenceTest.
class CatalogNotFoundException(message: String) : ResourceNotFoundException(message, code = "CATALOG_NOT_FOUND")
class CatalogValidationException(val violations: List<SchemaViolation>) : RuntimeException("catalog content is invalid")
class CatalogPreconditionFailedException(message: String) : RuntimeException(message)
class CatalogPreconditionRequiredException(message: String) : RuntimeException(message)

// #10911 phase 2: extends the libs-domain base, mapped 409 by ResourceConflictExceptionMapper with
// the same "CATALOG_CONFLICT" code the deleted local CatalogConflictExceptionMapper used.
class CatalogConflictException(message: String, cause: Throwable? = null) :
    ResourceConflictException(message, code = "CATALOG_CONFLICT", cause = cause)
class CatalogForbiddenException(message: String) : RuntimeException(message)

@ApplicationScoped
@Suppress("TooManyFunctions")
class GenericCatalogService(
    private val repository: GenericCatalogRepository,
    private val validator: CatalogSchemaValidator,
    private val catalogJson: CatalogJson,
    private val clock: Clock,
    private val irSigner: IrSignerPort,
    private val irMlDsa: IrMlDsaSigning,
    private val simulationGate: PublishSimulationGate,
    private val legalTerms: LegalTermsPort,
) {
    @Inject
    internal lateinit var publicationRule: PublicationRule

    suspend fun listSchemas(): List<CatalogSchema> = repository.listSchemas()

    suspend fun findSchema(ref: SchemaRef): CatalogSchema = repository.findSchema(ref)
        ?: throw CatalogNotFoundException("schema $ref not found")

    suspend fun validate(ref: SchemaRef, attributes: JsonNode): List<SchemaViolation> {
        val schema = findSchema(ref)
        return when (val result = validator.validate(schema, catalogJson.toObject(attributes))) {
            SchemaValidationResult.Valid -> emptyList()
            is SchemaValidationResult.Invalid -> result.violations
        }
    }

    suspend fun createSpecification(specification: ProductSpecification, actorId: String): ProductSpecification {
        findSchema(specification.schemaRef)
        return repository.createSpecification(specification, actorId)
    }

    suspend fun listSpecifications(): List<ProductSpecification> = repository.listSpecifications()

    suspend fun findSpecification(id: UUID): ProductSpecification = repository.findSpecification(id)
        ?: throw CatalogNotFoundException("specification $id not found")

    suspend fun createOffering(
        specificationId: UUID,
        code: String,
        market: MarketContext,
        actorId: String,
    ): ProductOffering {
        findSpecification(specificationId)
        return repository.createOffering(
            ProductOffering(specificationId = specificationId, code = code, market = market),
            actorId,
        )
    }

    suspend fun listOfferings(specificationId: UUID?): List<ProductOffering> = repository.listOfferings(specificationId)

    suspend fun findOffering(id: UUID): ProductOffering = repository.findOffering(id)
        ?: throw CatalogNotFoundException("offering $id not found")

    suspend fun createDraft(
        offeringId: UUID,
        schemaRef: SchemaRef,
        content: RevisionContent,
        effectiveFrom: Instant?,
        effectiveTo: Instant?,
        actorId: String,
    ): ProductRevision {
        val offering = findOffering(offeringId)
        val specification = findSpecification(offering.specificationId)
        require(schemaRef.id == specification.schemaRef.id) {
            "a revision may advance its schema version but may not change its schema family"
        }
        findSchema(schemaRef)
        validateOrThrow(schemaRef, content.attributes)
        requireLegalBinding(offering, schemaRef, content)
        parseBehaviour(content)
        validateRelationshipReferences(offeringId, content)
        val now = Instant.now(clock)
        return repository.createDraft(
            ProductRevision(
                offeringId = offeringId,
                number = 1, // repository allocates the offering-scoped number while holding its lock
                schemaRef = schemaRef,
                content = content,
                effectiveFrom = effectiveFrom,
                effectiveTo = effectiveTo,
                makerId = actorId,
                createdAt = now,
                updatedAt = now,
            ),
            actorId,
        )
    }

    suspend fun findRevision(id: UUID): ProductRevision = repository.findRevision(id)
        ?: throw CatalogNotFoundException("revision $id not found")

    /**
     * Runs between the simulation verdict and the publishing transaction. A seam for the test that
     * proves stale evidence is refused when the baseline moves in that window; production never sets it.
     */
    internal var beforePublishTransaction: suspend () -> Unit = {}

    suspend fun findSimulationEvidence(revisionId: UUID): PublishSimulationEvidence? =
        repository.findSimulationEvidence(revisionId)

    suspend fun listRevisions(offeringId: UUID): List<ProductRevision> {
        findOffering(offeringId)
        return repository.listRevisions(offeringId)
    }

    suspend fun updateDraft(
        revisionId: UUID,
        expectedRevision: Long,
        content: RevisionContent,
        effectiveFrom: Instant?,
        effectiveTo: Instant?,
        actorId: String,
    ): ProductRevision {
        val existing = findRevision(revisionId)
        requireExpected(existing, expectedRevision)
        if (existing.state != RevisionState.DRAFT) {
            throw CatalogConflictException("published revisions are immutable")
        }
        validateOrThrow(existing.schemaRef, content.attributes)
        requireLegalBinding(findOffering(existing.offeringId), existing.schemaRef, content)
        parseBehaviour(content)
        validateRelationshipReferences(existing.offeringId, content)
        return repository.updateDraft(
            existing.copy(
                content = content,
                effectiveFrom = effectiveFrom,
                effectiveTo = effectiveTo,
                makerId = actorId,
                checkerId = null,
                reason = null,
                contentHash = null,
                updatedAt = Instant.now(clock),
            ),
            actorId,
        )
    }

    suspend fun publish(revisionId: UUID, expectedRevision: Long, checkerId: String, reason: String): ProductRevision {
        val draft = findRevision(revisionId)
        if (draft.content.behaviour != null) {
            // ADR-0352 §7: an IR-bearing revision is its own four-eyes action (catalog.publish-ir) and is
            // signed on the way out; the plain publish path must never let one through unsigned.
            throw CatalogConflictException("revision carries product IR; publish it through publish-ir")
        }
        requirePublicationAdmission(draft, expectedRevision, checkerId, reason)
        return publishChecked(draft, expectedRevision, checkerId, reason, irSignature = null)
    }

    /**
     * Publishes an IR-bearing revision (ADR-0352 §4, §7): validates the IR, computes its canonical
     * `revisionHash`, obtains the publish-path signature over the revision identity envelope
     * (product code, revision id and number, IR version, hash) and stores it next to
     * the revision in the same transaction. A revision without IR is refused — use [publish].
     */
    suspend fun publishIr(
        revisionId: UUID,
        expectedRevision: Long,
        checkerId: String,
        reason: String,
        acknowledgementReason: String? = null,
        expectedReviewSha256: String? = null,
    ): ProductRevision {
        val draft = findRevision(revisionId)
        val ir = parseBehaviour(draft.content)
            ?: throw CatalogConflictException("revision carries no product IR; publish it through publish")
        requirePublicationAdmission(draft, expectedRevision, checkerId, reason)
        // ADR-0352 §11.4 simulation gate: refused here, before anything is signed; the verdict is
        // recorded (and its baseline re-checked) inside the publishing transaction.
        val verdict = simulate(draft, ir)
        val acknowledgement = simulationGate.admit(
            verdict,
            acknowledgementReason?.let {
                require(it.isNotBlank()) { "simulationAcknowledgement.reason must not be blank" }
                SimulationAcknowledgement(checkerId, it)
            },
            expectedReviewSha256,
        )
        beforePublishTransaction()
        val simulation = PublishSimulationEvidence(
            id = Ids.newId(),
            revisionId = draft.id,
            verdict = verdict,
            acknowledgement = acknowledgement,
            recordedAt = Instant.now(clock),
        )
        // Transit `sign` is a blocking HTTP call (and may log in first); never on the event loop.
        val signature = try {
            // ADR-0352 §4: the signature binds the whole revision identity, not the bare hash, so it
            // cannot be presented under another product's or another revision's pin.
            val identity = RevisionIdentity(
                productCode = ir.productCode,
                revisionId = draft.id,
                revisionNumber = draft.number,
                irVersion = ir.irVersion,
                revisionHash = ir.revisionHash,
            )
            withContext(Dispatchers.IO) {
                // ADR-0403 D5: the ML-DSA-87 half (format=dual) is over the SAME envelope and is
                // self-verified by its signer before it is returned; a failure of either half refuses
                // the publication, so a dual-format catalog never persists a classical-only revision.
                irSigner.sign(identity) to irMlDsa.signer?.signMlDsa(identity)
            }
        } catch (e: IrSigningException) {
            throw CatalogConflictException("revision cannot be signed: ${e.message}", e)
        }
        val (classical, mlDsa) = signature
        val evidence = RevisionIrSignature(
            revisionHash = ir.revisionHash,
            keyId = classical.keyId,
            algorithm = classical.algorithm,
            signature = classical.signature,
            // Match PostgreSQL timestamp precision before returning or persisting the evidence.
            signedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS),
            mlDsaKeyId = mlDsa?.keyId,
            mlDsaSignature = mlDsa?.signature,
        )
        return publishChecked(draft, expectedRevision, checkerId, reason, evidence, simulation)
    }

    /** The instant the gate's baseline is read at: the draft's effective start, or now if it has none. */
    fun baselineInstant(draft: ProductRevision): Instant = draft.effectiveFrom ?: Instant.now(clock)

    /**
     * The gate's verdict for [draft] against the offering's currently effective published revision:
     * read-only, and the same computation publish-ir runs. A baseline without IR is no IR baseline.
     */
    suspend fun simulate(draft: ProductRevision, ir: ProductRevisionIr): PublishSimulationVerdict {
        // The baseline is the revision the draft will SUPERSEDE: the one effective at the draft's own
        // start, which is exactly the predecessor preparePublication truncates. Choosing "effective
        // now" would let a future-dated draft skip a revision scheduled between now and its start.
        val baseline = repository.findPublished(draft.offeringId, baselineInstant(draft))
        val baselineIr = baseline?.let {
            try {
                parseBehaviour(it.content)
            } catch (e: ProductIrValidationException) {
                throw CatalogConflictException("published revision ${it.id} carries IR that no longer parses", e)
            }
        }
        val currency = (draft.content.attributes.values[CURRENCY_ATTRIBUTE] as? CatalogValue.TextValue)?.value
            ?: DEFAULT_SIMULATION_CURRENCY
        return withContext(Dispatchers.Default) {
            simulationGate.evaluate(draft.offeringId, ir, baseline?.id, baselineIr, currency)
        }
    }

    private suspend fun requirePublicationAdmission(
        draft: ProductRevision,
        expectedRevision: Long,
        checkerId: String,
        reason: String,
    ) {
        requireExpected(draft, expectedRevision)
        if (draft.state != RevisionState.DRAFT) {
            throw CatalogConflictException("published revisions are immutable")
        }
        if (draft.makerId == checkerId) {
            throw CatalogForbiddenException("maker cannot publish their own revision")
        }
        require(reason.isNotBlank()) { "publication reason must not be blank" }
        requireExecutable(draft)
    }

    private suspend fun requireExecutable(draft: ProductRevision) {
        val offering = findOffering(draft.offeringId)
        val violations = publicationRule.violations(findSpecification(offering.specificationId), offering, draft)
        if (violations.isNotEmpty()) throw CatalogValidationException(violations)
    }

    private suspend fun publishChecked(
        draft: ProductRevision,
        expectedRevision: Long,
        checkerId: String,
        reason: String,
        irSignature: RevisionIrSignature?,
        simulation: PublishSimulationEvidence? = null,
    ): ProductRevision {
        validateOrThrow(draft.schemaRef, draft.content.attributes)
        // Re-checked at publication: the offering's market, or the bundled pack, may have changed
        // since the draft was written (ADR-0405).
        requireLegalBinding(findOffering(draft.offeringId), draft.schemaRef, draft.content, publishing = true)
        val publicationAt = Instant.now(clock)
        requirePublishableBundleComponents(draft, draft.effectiveFrom ?: publicationAt)
        val hash = catalogJson.sha256(catalogJson.toContentNode(draft.content))
        return repository.publishDraft(
            revisionId = draft.id,
            expectedRevision = expectedRevision,
            checkerId = checkerId,
            reason = reason,
            contentHash = hash,
            at = publicationAt,
            irSignature = irSignature,
            simulation = simulation,
        )
    }

    /**
     * The revision's IR as the parser sees it, or null when the content carries none. Throws
     * `ProductIrValidationException` (an `IllegalArgumentException`, mapped to 400) for an invalid
     * document — a draft that cannot be published is refused at the write, never at publication.
     */
    fun parseBehaviour(content: RevisionContent): ProductRevisionIr? = content.behaviour?.let(::parseIr)

    /**
     * ADR-0352 phase 5b: the Studio IR editor's dry run. The same [parseIr] a revision write runs, so
     * the editor cannot accept an IR the write would refuse, nor refuse one it would accept. Stores,
     * signs and publishes nothing.
     */
    fun lintIr(behaviour: CatalogValue): IrLintResult = try {
        val ir = parseIr(behaviour)
        IrLintResult(ir, ProductIrCanonical.canonicalJson(ir), emptyList())
    } catch (e: ProductIrValidationException) {
        IrLintResult(null, null, e.problems)
    }

    private fun parseIr(behaviour: CatalogValue): ProductRevisionIr = ProductIrParser.fromTree(behaviour.toPlainTree())

    @Suppress("ThrowsCount")
    suspend fun approveRevision(
        revisionId: UUID,
        expectedRevision: Long,
        role: String,
        issuer: String,
        subject: String,
        actorName: String,
        reason: String,
    ): RevisionApproval {
        val draft = findRevision(revisionId)
        requireExpected(draft, expectedRevision)
        val policy = approvalPolicy(draft)
            ?: throw CatalogConflictException(
                "schema ${draft.schemaRef.id}:${draft.schemaRef.version} declares no approval policy",
            )
        if (draft.state != RevisionState.DRAFT) {
            throw CatalogConflictException("only draft revisions accept role approvals")
        }
        if (policy.role(role) == null) {
            throw CatalogConflictException("approval role $role is not declared by the revision's schema")
        }
        policy.requireApprovable(draft)
        require(issuer.isNotBlank() && subject.isNotBlank()) { "authenticated approver is required" }
        require(actorName.isNotBlank() && reason.isNotBlank()) { "approver and reason are required" }
        require(reason.length <= MAX_APPROVAL_REASON_LENGTH) { "approval reason is too long" }
        if (draft.makerId in setOf(subject, actorName, catalogPrincipalKey(issuer, subject))) {
            throw CatalogForbiddenException("maker cannot approve their own revision")
        }
        validateOrThrow(draft.schemaRef, draft.content.attributes)
        return repository.approveRevision(revisionId, expectedRevision, role, issuer, subject, actorName, reason)
    }

    suspend fun revisionApprovals(revisionId: UUID): List<RevisionApproval> {
        val revision = findRevision(revisionId)
        if (approvalPolicy(revision) == null) {
            throw CatalogConflictException("revision's schema declares no approval policy")
        }
        return repository.revisionApprovals(revisionId)
    }

    /** Authorities that any registered policy binds to [role]; empty when no pack declares it. */
    suspend fun authoritiesForRole(role: String): Set<String> =
        listSchemas().mapNotNullTo(linkedSetOf()) { it.approvalPolicy?.role(role)?.authority }

    /** The approval policy of the revision's exact schema version, or null when it has none. */
    suspend fun approvalPolicy(revision: ProductRevision): RevisionApprovalPolicy? =
        findSchema(revision.schemaRef).approvalPolicy

    suspend fun findPublished(offeringId: UUID, effectiveAt: Instant): ProductRevision =
        repository.findPublished(offeringId, effectiveAt)
            ?: throw CatalogNotFoundException("no published offering $offeringId is effective at $effectiveAt")

    private suspend fun validateOrThrow(
        ref: SchemaRef,
        attributes: com.openbank.productcatalog.domain.catalog.CatalogValue.ObjectValue,
    ) {
        val schema = findSchema(ref)
        when (val result = validator.validate(schema, attributes)) {
            SchemaValidationResult.Valid -> Unit
            is SchemaValidationResult.Invalid -> throw CatalogValidationException(result.violations)
        }
    }

    /**
     * ADR-0405: the read-only legal terms that bind [offeringId] — one entry per market country,
     * with the pack revision and hash — or null when its schema declares no binding.
     */
    suspend fun legalTerms(offeringId: UUID): OfferingLegalTerms? {
        val offering = findOffering(offeringId)
        val schemaRef = findSpecification(offering.specificationId).schemaRef
        val binding = legalTerms.binding(schemaRef) ?: return null
        return OfferingLegalTerms(
            offeringId = offering.id,
            binding = binding,
            jurisdictions = offering.market.countries.sorted().map { country -> country to legalTerms.pack(country) },
        )
    }

    /**
     * Offerings in [country] whose revision published and effective at [effectiveAt] declares
     * attribute `capability` == [capability] (ADR-0405 D6). Returns every match: the caller, not the
     * catalog, decides what zero or several mean.
     */
    suspend fun qualifyingOfferings(
        capability: String,
        country: String,
        effectiveAt: Instant,
    ): List<Pair<ProductOffering, ProductRevision>> = repository.listOfferingsDeclaring(capability, country)
        .mapNotNull { offering ->
            repository.findPublished(offering.id, effectiveAt)
                ?.takeIf {
                    it.content.attributes.values[CAPABILITY_ATTRIBUTE] == CatalogValue.TextValue(capability)
                }
                ?.let { offering to it }
        }

    private fun requireLegalBinding(
        offering: ProductOffering,
        schemaRef: SchemaRef,
        content: RevisionContent,
        publishing: Boolean = false,
    ) {
        val binding = legalTerms.binding(schemaRef) ?: return requireUnboundCapabilityAbsent(schemaRef, content)
        val countries = offering.market.countries
        val written = binding.violations(countries, content.prices, legalTerms::pack, content.attributes)
        val published = if (publishing) binding.publishViolations(countries, legalTerms::pack) else emptyList()
        val violations = written + published
        if (violations.isNotEmpty()) throw CatalogValidationException(violations)
    }

    private fun requireUnboundCapabilityAbsent(schemaRef: SchemaRef, content: RevisionContent) {
        val violations = unboundCapabilityViolations(schemaRef, content.attributes)
        if (violations.isNotEmpty()) throw CatalogValidationException(violations)
    }

    private fun requireExpected(revision: ProductRevision, expected: Long) {
        if (revision.revision != expected) {
            throw CatalogPreconditionFailedException(
                "revision ${revision.id} was modified (expected $expected, current ${revision.revision})",
            )
        }
    }

    private companion object {
        const val MAX_APPROVAL_REASON_LENGTH = 4_096
        const val CAPABILITY_ATTRIBUTE = "capability"

        /** The attribute the simulated holdings take their currency from; the gate's default otherwise. */
        const val CURRENCY_ATTRIBUTE = "currency"
        const val DEFAULT_SIMULATION_CURRENCY = "EUR"
    }

    /**
     * Relationships retain stable offering references rather than copying terms. Checking them
     * while drafting makes invalid references visible before an approval is requested.
     */
    private suspend fun validateRelationshipReferences(offeringId: UUID, content: RevisionContent) {
        val relationships = content.relationships
        require(relationships.none { it.targetOfferingId == offeringId }) {
            "an offering cannot reference itself"
        }
        require(relationships.distinctBy { it.kind to it.targetOfferingId }.size == relationships.size) {
            "offering relationships must be unique"
        }
        relationships.forEach { relationship -> findOffering(relationship.targetOfferingId) }
    }

    /** A published bundle may contain only effective, published offerings and may not form a cycle. */
    private suspend fun requirePublishableBundleComponents(draft: ProductRevision, effectiveAt: Instant) {
        val bundleMarket = findOffering(draft.offeringId).market
        draft.content.relationships
            .filter { it.kind == RelationshipKind.BUNDLE }
            .forEach { relationship ->
                requirePublishedBundlePath(
                    offeringId = relationship.targetOfferingId,
                    effectiveAt = effectiveAt,
                    path = setOf(draft.offeringId),
                    bundleMarket = bundleMarket,
                )
            }
    }

    private suspend fun requirePublishedBundlePath(
        offeringId: UUID,
        effectiveAt: Instant,
        path: Set<UUID>,
        bundleMarket: MarketContext,
    ) {
        if (offeringId in path) {
            throw CatalogConflictException("bundle relationships must not form a cycle")
        }
        requireBundleMarketCompatibility(bundleMarket, findOffering(offeringId).market, offeringId)
        val component = repository.findPublished(offeringId, effectiveAt)
            ?: throw CatalogConflictException("bundle component $offeringId is not published")
        component.content.relationships
            .filter { it.kind == RelationshipKind.BUNDLE }
            .forEach { child ->
                requirePublishedBundlePath(child.targetOfferingId, effectiveAt, path + offeringId, bundleMarket)
            }
    }

    /** A bundle can narrow an audience, but it must never make a component available more broadly. */
    private fun requireBundleMarketCompatibility(
        bundle: MarketContext,
        component: MarketContext,
        componentOfferingId: UUID,
    ) {
        listOf(
            "brands" to (bundle.brands to component.brands),
            "countries" to (bundle.countries to component.countries),
            "channels" to (bundle.channels to component.channels),
            "segments" to (bundle.segments to component.segments),
            "locales" to (bundle.locales to component.locales),
        ).forEach { (dimension, audiences) ->
            val (bundleAudience, componentAudience) = audiences
            require(
                componentAudience.isEmpty() ||
                    (bundleAudience.isNotEmpty() && bundleAudience.all(componentAudience::contains)),
            ) {
                "bundle $dimension must not be broader than component $componentOfferingId"
            }
        }
    }
}

/** Outcome of [GenericCatalogService.lintIr]: either a parsed IR with its canonical bytes, or problems. */
data class IrLintResult(
    val ir: ProductRevisionIr?,
    val canonicalJson: String?,
    val problems: List<ProductIrValidationException.Problem>,
)
