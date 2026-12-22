// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.market.PassportMode
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.CatalogNotFoundException
import com.openbank.productcatalog.domain.passport.CheckOutcome
import com.openbank.productcatalog.domain.passport.PassportAccountOperation
import com.openbank.productcatalog.domain.passport.PassportAdmissionDecision
import com.openbank.productcatalog.domain.passport.PassportAdmissionQuery
import com.openbank.productcatalog.domain.passport.PassportAdmissionSimulator
import com.openbank.productcatalog.domain.passport.PassportCheck
import com.openbank.productcatalog.domain.passport.PassportCommitmentOperation
import com.openbank.productcatalog.domain.passport.PassportGrantState
import com.openbank.productcatalog.domain.passport.PassportGrantView
import com.openbank.productcatalog.domain.passport.PassportOperation
import com.openbank.productcatalog.domain.passport.PassportRefusalReason
import com.openbank.productcatalog.infrastructure.persistence.PassportGrantFilter
import com.openbank.productcatalog.infrastructure.persistence.PassportGrantReadRepository
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import com.openbank.productcatalog.infrastructure.security.PassportGrantEvidenceAccess
import io.quarkus.runtime.LaunchMode
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Read-only view of passport grants and a pure admission dry run (admin-UI slice U2).
 * Nothing here issues, consumes or records a permit, refusal, outbox row or grant change.
 */
@Path("/api/v2/passport-grants")
@Produces(MediaType.APPLICATION_JSON)
class PassportGrantReadResource(
    private val grants: PassportGrantReadRepository,
    private val clock: Clock,
    private val evidenceAccess: PassportGrantEvidenceAccess,
) {
    @GET
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, CatalogRoles.READ, CatalogRoles.PUBLISH)
    @Authorize(action = "catalog.passportGrant.list")
    suspend fun list(
        @QueryParam("hostCountry") hostCountry: String?,
        @QueryParam("mode") mode: String?,
        @QueryParam("offeringId") offeringId: String?,
        @QueryParam("state") state: String?,
        @QueryParam("after") after: String?,
        @QueryParam("limit") limit: String?,
    ): PassportGrantPage {
        val pageSize = limit?.let { it.toIntOrNull() ?: -1 } ?: DEFAULT_LIMIT
        require(pageSize in 1..MAX_LIMIT) { "query parameter 'limit' must be between 1 and $MAX_LIMIT" }
        require(hostCountry == null || COUNTRY.matches(hostCountry)) { "query parameter 'hostCountry' is invalid" }
        val now = clock.instant()
        val full = evidenceAccess.mayReadDecisionEvidence()
        val items = grants.list(
            PassportGrantFilter(
                hostCountry = hostCountry,
                mode = mode?.let { parseEnum<PassportMode>("mode", it) },
                offeringId = offeringId?.let { parseUuid("offeringId", it) },
                state = state?.let { parseEnum<PassportGrantState>("state", it) },
                after = after?.let { parseUuid("after", it) },
                limit = pageSize,
                at = now,
            ),
        ).map { it.toDto(now, full) }
        return PassportGrantPage(items, if (items.size == pageSize) items.last().grantId.toString() else null)
    }

    @GET
    @Path("/{grantId}")
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, CatalogRoles.READ, CatalogRoles.PUBLISH)
    @Authorize(action = "catalog.passportGrant.read", resource = "#grantId")
    suspend fun get(@PathParam("grantId") grantId: String): PassportGrantDto {
        val id = parseUuid("grantId", grantId)
        val grant = grants.find(id) ?: throw CatalogNotFoundException("passport grant not found")
        return grant.toDto(clock.instant(), evidenceAccess.mayReadDecisionEvidence())
    }

    @POST
    @Path("/simulate")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, CatalogRoles.READ, CatalogRoles.PUBLISH)
    @Authorize(action = "catalog.passportGrant.read")
    suspend fun simulate(request: PassportAdmissionSimulationRequest?): PassportAdmissionSimulationDto {
        val query = requireNotNull(request) { "request body is required" }.toQuery(clock.instant())
        val revision = grants.revision(query.revisionId)
        val candidates = revision?.let { grants.candidates(it.offeringId, query.evaluationTime) }.orEmpty()
        val result = PassportAdmissionSimulator.simulate(
            query,
            revision,
            candidates,
            branchAccountsEnabled = LaunchMode.current() == LaunchMode.TEST,
        )
        return PassportAdmissionSimulationDto(
            wouldAdmit = result.wouldAdmit,
            decision = result.decision,
            matchingGrantIds = result.matchingGrantIds,
            reasonCode = result.reason,
            reasonMessage = result.reason?.message,
            evaluationTime = query.evaluationTime.toString(),
            candidates = result.candidates.map { c ->
                SimulatedCandidate(c.grantId, c.checks.map { SimulatedCheck(it.check, it.outcome) })
            },
        )
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        val COUNTRY = Regex("^[A-Z]{2}$")
    }
}

private fun parseOperation(value: String): PassportOperation =
    PassportAccountOperation.entries.firstOrNull { it.name == value }
        ?: PassportCommitmentOperation.entries.firstOrNull { it.name == value }
        ?: throw IllegalArgumentException("parameter 'operation' must be one of OPEN, ACTIVATE, SIGN, DISBURSE")

internal fun parseUuid(name: String, value: String): UUID = runCatching { UUID.fromString(value) }.getOrNull()
    ?: throw IllegalArgumentException("parameter '$name' must be a UUID")

internal inline fun <reified E : Enum<E>> parseEnum(name: String, value: String): E =
    enumValues<E>().firstOrNull { it.name == value }
        ?: throw IllegalArgumentException("parameter '$name' must be one of ${enumValues<E>().joinToString()}")

data class PassportAdmissionSimulationRequest(
    val bankId: String? = null,
    val establishmentId: String? = null,
    val hostCountry: String? = null,
    val mode: String? = null,
    val offeringId: String? = null,
    val revisionId: String? = null,
    val channel: String? = null,
    val customerSegment: String? = null,
    val packSetDigest: String? = null,
    val operation: String? = null,
    val evaluationTime: String? = null,
) {
    fun toQuery(now: Instant): PassportAdmissionQuery {
        val country = requireNotNull(hostCountry) { "hostCountry is required" }
        require(COUNTRY.matches(country)) { "hostCountry is invalid" }
        val channelValue = requireNotNull(channel) { "channel is required" }
        val segment = requireNotNull(customerSegment) { "customerSegment is required" }
        require(listOf(channelValue, segment).all { it.isNotBlank() && it.length <= MAX_FIELD }) {
            "channel and customerSegment must be non-blank and bounded"
        }
        require(packSetDigest == null || DIGEST.matches(packSetDigest)) { "packSetDigest is invalid" }
        return PassportAdmissionQuery(
            bankId = parseUuid("bankId", requireNotNull(bankId) { "bankId is required" }),
            establishmentId = parseUuid(
                "establishmentId",
                requireNotNull(establishmentId) { "establishmentId is required" },
            ),
            hostCountry = country,
            mode = parseEnum("mode", requireNotNull(mode) { "mode is required" }),
            revisionId = parseUuid("revisionId", requireNotNull(revisionId) { "revisionId is required" }),
            offeringId = offeringId?.let { parseUuid("offeringId", it) },
            channel = channelValue,
            customerSegment = segment,
            packSetDigest = packSetDigest,
            operation = operation?.let(::parseOperation) ?: PassportAccountOperation.OPEN,
            evaluationTime = evaluationTime?.let {
                runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull()
                    ?: throw IllegalArgumentException("evaluationTime must be an RFC 3339 date-time")
            } ?: now,
        )
    }

    private companion object {
        const val MAX_FIELD = 240
        val COUNTRY = Regex("^[A-Z]{2}$")
        val DIGEST = Regex("^[a-f0-9]{64}$")
    }
}

data class PassportGrantPage(val items: List<PassportGrantDto>, val nextCursor: String?)

data class PassportGrantDto(
    val grantId: UUID,
    val state: PassportGrantState,
    val stateEvaluatedAt: String,
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: String,
    val mode: PassportMode,
    val offeringId: UUID,
    val channel: String,
    val customerSegment: String,
    val packSetDigest: String,
    val approvedAt: String?,
    val effectiveFrom: String,
    val effectiveUntil: String,
    val revokedAt: String?,
    /**
     * False for a plain catalogue reader: then evidenceRef, proposedBy, approvedBy, approvalReason,
     * revokedBy and revokeReason are omitted. Only a strongly authenticated Admin UI staff member with
     * PUBLISH or an approval authority receives them ([PassportGrantEvidenceAccess]).
     */
    val decisionEvidenceIncluded: Boolean,
    val evidenceRef: String? = null,
    val proposedBy: UUID? = null,
    val approvedBy: UUID? = null,
    val approvalReason: String? = null,
    val revokedBy: UUID? = null,
    val revokeReason: String? = null,
)

private fun PassportGrantView.toDto(now: Instant, includeDecisionEvidence: Boolean) = PassportGrantDto(
    grantId = id,
    state = stateAt(now),
    stateEvaluatedAt = now.toString(),
    bankId = bankId,
    establishmentId = establishmentId,
    hostCountry = hostCountry,
    mode = mode,
    offeringId = offeringId,
    channel = channel,
    customerSegment = customerSegment,
    packSetDigest = packSetDigest,
    approvedAt = approvedAt?.toString(),
    effectiveFrom = effectiveFrom.toString(),
    effectiveUntil = effectiveUntil.toString(),
    revokedAt = revokedAt?.toString(),
    decisionEvidenceIncluded = includeDecisionEvidence,
    evidenceRef = evidenceRef.takeIf { includeDecisionEvidence },
    proposedBy = proposedBy.takeIf { includeDecisionEvidence },
    approvedBy = approvedBy.takeIf { includeDecisionEvidence },
    approvalReason = approvalReason.takeIf { includeDecisionEvidence },
    revokedBy = revokedBy.takeIf { includeDecisionEvidence },
    revokeReason = revokeReason.takeIf { includeDecisionEvidence },
)

data class SimulatedCheck(val check: PassportCheck, val outcome: CheckOutcome)

data class SimulatedCandidate(val grantId: UUID, val checks: List<SimulatedCheck>)

data class PassportAdmissionSimulationDto(
    val wouldAdmit: Boolean,
    val decision: PassportAdmissionDecision,
    val matchingGrantIds: List<UUID>,
    val reasonCode: PassportRefusalReason?,
    val reasonMessage: String?,
    val evaluationTime: String,
    val candidates: List<SimulatedCandidate>,
)
