// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.elevation.elevationSubject
import com.openbank.legalprocess.elevation.restrictedCaseId
import com.openbank.legalprocess.elevation.restrictedClearance
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.money.CurrencyCode
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@JsonIgnoreProperties(ignoreUnknown = false)
internal data class EffectScopeRequest
@JsonCreator
constructor(
    @JsonProperty("type") val type: String?,
    @JsonProperty("id") val id: UUID?,
    @JsonProperty("currency") val currency: String?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

@JsonIgnoreProperties(ignoreUnknown = false)
internal data class EffectExtentRequest
@JsonCreator
constructor(
    @JsonProperty("type") val type: String?,
    @JsonProperty("value") val value: BigDecimal?,
    @JsonProperty("currency") val currency: String?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

/** Maker step. No reason code, no free text: only the terms that drive the effect. */
@JsonIgnoreProperties(ignoreUnknown = false)
internal data class ProposeRestrictionRequest
@JsonCreator
constructor(
    @JsonProperty("instrumentId") val instrumentId: UUID?,
    @JsonProperty("restrictionId") val restrictionId: UUID?,
    @JsonProperty("expectedRevision") val expectedRevision: Long?,
    @JsonProperty("scope") val scope: EffectScopeRequest?,
    @JsonProperty("disposition") val disposition: String?,
    @JsonProperty("extent") val extent: EffectExtentRequest?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

/** Checker step: the second person restates the revision and the digest they reviewed. */
@JsonIgnoreProperties(ignoreUnknown = false)
internal data class ConfirmRestrictionRequest
@JsonCreator
constructor(
    @JsonProperty("revision") val revision: Long?,
    @JsonProperty("contentSha256") val contentSha256: String?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

/**
 * ADR-0397 D2/D5 legal restriction effects. Officers and supervisors propose; approvers and
 * supervisors confirm, never their own proposal. A confirmed revision is projected to the ledger
 * fence and openbank.restriction.snapshots by [RestrictionOutboxRelay]; until both delivered it the
 * view reports `effectPending`.
 */
@Path("/api/v1/legal-cases/{caseId}/restrictions")
@Produces(MediaType.APPLICATION_JSON)
internal class LegalRestrictionEffectResource(
    private val store: PostgresRestrictionEffectStore,
    private val identity: SecurityIdentity,
) {
    @GET
    @RolesAllowed(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
    @Authorize(action = "legal.restriction.inspect", resource = "#caseId")
    fun list(@PathParam("caseId") caseId: UUID): Response = handle { Response.ok(store.list(actor(), caseId)) }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed(LEGAL_OFFICER, LEGAL_SUPERVISOR)
    @Authorize(action = "legal.restriction.propose", resource = "#caseId")
    fun propose(@PathParam("caseId") caseId: UUID, request: ProposeRestrictionRequest?): Response = handle {
        val r = requireNotNull(request)
        val disposition = ProposedDisposition.entries.firstOrNull { it.name == r.disposition }?.disposition
            ?: throw IllegalArgumentException("disposition must be HOLD or RELEASE")
        Response.status(Response.Status.CREATED).entity(
            store.propose(
                actor(write = PROPOSE_ROLES),
                ProposeRestriction(
                    caseId = caseId,
                    instrumentId = requireNotNull(r.instrumentId),
                    restrictionId = r.restrictionId,
                    expectedRevision = requireNotNull(r.expectedRevision),
                    scope = r.scope?.toDomain(),
                    disposition = disposition,
                    extent = r.extent?.toDomain(),
                ),
            ),
        )
    }

    @POST
    @Path("/{restrictionId}/confirmation")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed(LEGAL_APPROVER, LEGAL_SUPERVISOR)
    @Authorize(action = "legal.restriction.confirm", resource = "#caseId")
    fun confirm(
        @PathParam("caseId") caseId: UUID,
        @PathParam("restrictionId") restrictionId: UUID,
        request: ConfirmRestrictionRequest?,
    ): Response = handle {
        val r = requireNotNull(request)
        Response.ok(
            store.confirm(
                actor(write = CONFIRM_ROLES),
                caseId,
                restrictionId,
                requireNotNull(r.revision),
                requireNotNull(r.contentSha256),
                Instant.now(),
            ),
        )
    }

    private fun actor(write: Set<String>? = null): LegalCaseActor {
        val scope = restrictedCaseId(identity)
        val mayWrite =
            scope == null && write?.any(identity::hasRole) == true && ServiceAccountIdentity.isHumanStaff(identity)
        if (write != null && !mayWrite) {
            throw ForbiddenException()
        }
        val subject = identity.principal.name
        if (subject.isBlank() || subject.length > MAX_SUBJECT) throw ForbiddenException()
        return LegalCaseActor(
            subject,
            restrictedClearance(identity),
            restrictedCaseId = scope,
            personSub = elevationSubject(identity),
        )
    }

    private fun handle(block: () -> Response.ResponseBuilder): Response {
        val response = try {
            block()
        } catch (_: RestrictionEffectMissing) {
            Response.status(Response.Status.NOT_FOUND)
        } catch (_: FourEyesViolation) {
            Response.status(Response.Status.FORBIDDEN)
        } catch (_: RestrictionEffectConflict) {
            Response.status(Response.Status.CONFLICT)
        } catch (_: IllegalArgumentException) {
            Response.status(Response.Status.BAD_REQUEST)
        }
        return response.header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff").build()
    }

    private companion object {
        const val MAX_SUBJECT = 255
        val PROPOSE_ROLES = setOf(LEGAL_OFFICER, LEGAL_SUPERVISOR)
        val CONFIRM_ROLES = setOf(LEGAL_APPROVER, LEGAL_SUPERVISOR)
    }
}

private fun EffectScopeRequest.toDomain(): EffectScope = EffectScope(
    type = EffectScopeType.entries.firstOrNull { it.name == type }
        ?: throw IllegalArgumentException("scope.type must be PARTY, ACCOUNT or POCKET"),
    id = requireNotNull(id) { "scope.id is required" },
    currency = currency?.let(CurrencyCode::of),
)

private fun EffectExtentRequest.toDomain(): EffectExtent = when (type) {
    "FULL" -> {
        require(value == null && currency == null) { "FULL carries no amount" }
        EffectExtent.Full
    }

    "LIMITED" -> EffectExtent.Limited(requireNotNull(value), CurrencyCode.of(requireNotNull(currency)))

    else -> throw IllegalArgumentException("extent.type must be FULL or LIMITED")
}
