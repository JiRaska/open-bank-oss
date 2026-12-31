// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.elevation.restrictedCaseId
import com.openbank.legalprocess.elevation.restrictedClearance
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.legalprocess.review.inboxMailboxNamespaces
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Instant
import java.util.Optional
import java.util.UUID

@JsonIgnoreProperties(ignoreUnknown = false)
@Suppress("LongParameterList")
internal data class LegalInstrumentSnapshotRequest
@JsonCreator
constructor(
    @JsonProperty("kind") val kind: String?,
    @JsonProperty("jurisdiction") val jurisdiction: String?,
    @JsonProperty("subjectPartyId") val subjectPartyId: UUID?,
    @JsonProperty("issuedAt") val issuedAt: Instant?,
    @JsonProperty("servedAt") val servedAt: Instant?,
    @JsonProperty("publishedAt") val publishedAt: Instant?,
    @JsonProperty("triggerAt") val triggerAt: Instant?,
    @JsonProperty("knownAt") val knownAt: Instant?,
    @JsonProperty("authorityReference") val authorityReference: String?,
    @JsonProperty("evidenceReference") val evidenceReference: String?,
    @JsonProperty("evidenceDigest") val evidenceDigest: String?,
    @JsonProperty("evidenceReceiptId") val evidenceReceiptId: UUID?,
    @JsonProperty("packRevision") val packRevision: String?,
    @JsonProperty("reviewData") val reviewData: Map<String, String>?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

@JsonIgnoreProperties(ignoreUnknown = false)
internal data class CreateLegalCaseRequest
@JsonCreator
constructor(
    @JsonProperty("reference") val reference: String?,
    @JsonProperty("restricted") val restricted: Boolean?,
    @JsonProperty("instrument") val instrument: LegalInstrumentSnapshotRequest?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

@JsonIgnoreProperties(ignoreUnknown = false)
internal data class LegalCaseAssignmentRequest
@JsonCreator
constructor(
    @JsonProperty("expectedRevision") val expectedRevision: Int?,
    @JsonProperty("assignee") val assignee: String?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

@JsonIgnoreProperties(ignoreUnknown = false)
internal data class CreateLegalInstrumentRevisionRequest
@JsonCreator
constructor(
    @JsonProperty("expectedRevision") val expectedRevision: Int?,
    @JsonProperty("instrument") val instrument: LegalInstrumentSnapshotRequest?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

@Path("/api/v1/legal-cases")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_OFFICER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal class LegalCaseResource(
    private val store: PostgresLegalCaseStore,
    private val identity: SecurityIdentity,
    private val metrics: LegalCaseMetrics,
    @ConfigProperty(name = "legal.inbox.mailboxes") private val mailboxKeys: Optional<List<String>>,
) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.case.create")
    fun create(request: CreateLegalCaseRequest?): Response = handle(LegalCaseOperation.CREATE) {
        requireNotNull(request)
        val command = CreateLegalCase(
            reference = requireNotNull(request.reference),
            restricted = requireNotNull(request.restricted),
            instrument = requireNotNull(request.instrument).toSnapshot(),
        )
        Response.status(Response.Status.CREATED).entity(store.create(actor(write = true), command))
    }

    @GET
    @Authorize(action = "legal.case.browse")
    fun list(@QueryParam("offset") @DefaultValue("0") offset: Int): Response = handle(LegalCaseOperation.LIST) {
        Response.ok(store.list(actor(), offset))
    }

    @GET
    @Path("/{caseId}")
    @Authorize(action = "legal.case.inspect", resource = "#caseId")
    fun detail(@PathParam("caseId") caseId: UUID): Response = handle(LegalCaseOperation.READ_DETAIL) {
        Response.ok(store.detail(caseId, actor()))
    }

    @POST
    @Path("/{caseId}/assignment")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.case.assign", resource = "#caseId")
    fun assign(@PathParam("caseId") caseId: UUID, request: LegalCaseAssignmentRequest?): Response =
        handle(LegalCaseOperation.ASSIGN) {
            requireNotNull(request)
            Response.ok(
                store.assign(
                    caseId,
                    actor(write = true),
                    requireNotNull(request.expectedRevision),
                    requireNotNull(request.assignee),
                ),
            )
        }

    @POST
    @Path("/{caseId}/instruments/{instrumentId}/revisions")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.case.instrument.revise", resource = "#caseId")
    fun revise(
        @PathParam("caseId") caseId: UUID,
        @PathParam("instrumentId") instrumentId: UUID,
        request: CreateLegalInstrumentRevisionRequest?,
    ): Response = handle(LegalCaseOperation.REVISE_INSTRUMENT) {
        requireNotNull(request)
        Response.ok(
            store.reviseInstrument(
                caseId,
                instrumentId,
                actor(write = true),
                requireNotNull(request.expectedRevision),
                requireNotNull(request.instrument).toSnapshot(),
            ),
        )
    }

    @GET
    @Path("/{caseId}/timeline")
    @Authorize(action = "legal.case.timeline.inspect", resource = "#caseId")
    fun timeline(@PathParam("caseId") caseId: UUID): Response = handle(LegalCaseOperation.READ_TIMELINE) {
        Response.ok(store.timeline(caseId, actor()))
    }

    private fun actor(write: Boolean = false): LegalCaseActor {
        val scope = restrictedCaseId(identity)
        val mayWrite =
            scope == null && WRITE_ROLES.any(identity::hasRole) && ServiceAccountIdentity.isHumanStaff(identity)
        if (write && !mayWrite) throw ForbiddenException()
        val subject = identity.principal.name
        if (subject.isBlank() || subject.length > MAX_SUBJECT) throw ForbiddenException()
        return LegalCaseActor(
            subject,
            restrictedClearance(identity),
            inboxMailboxNamespaces(mailboxKeys.orElse(emptyList())),
            scope,
        )
    }

    private fun handle(operation: LegalCaseOperation, block: () -> Response.ResponseBuilder): Response {
        val response = try {
            block().also { metrics.operation(operation) }
        } catch (_: LegalCaseMissing) {
            Response.status(Response.Status.NOT_FOUND)
        } catch (_: RestrictedReceiptRequiresRestrictedCase) {
            Response.status(Response.Status.FORBIDDEN)
        } catch (_: LegalCaseConflict) {
            metrics.conflict(operation)
            Response.status(Response.Status.CONFLICT)
        } catch (_: IllegalArgumentException) {
            Response.status(Response.Status.BAD_REQUEST)
        }
        return response.header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff").build()
    }

    private companion object {
        const val MAX_SUBJECT = 255
        val WRITE_ROLES = setOf(LEGAL_OFFICER, LEGAL_SUPERVISOR)
    }
}

private fun LegalInstrumentSnapshotRequest.toSnapshot(): LegalInstrumentSnapshot {
    val receiptId = evidenceReceiptId
    require(receiptId == null || (evidenceReference == null && evidenceDigest == null)) {
        "Supply one evidence source"
    }
    val reference = receiptId?.let(::caseReceiptEvidenceReference) ?: requireNotNull(evidenceReference)
    // An intake selection receives its digest from the stored evidence, inside the case transaction.
    val digest = if (receiptId == null) requireNotNull(evidenceDigest).also { require(it.isNotBlank()) } else ""
    return LegalInstrumentSnapshot(
        kind = LegalInstrumentKind.parse(kind),
        jurisdiction = requireNotNull(jurisdiction),
        subjectPartyId = requireNotNull(subjectPartyId),
        issuedAt = requireNotNull(issuedAt),
        servedAt = servedAt,
        publishedAt = publishedAt,
        triggerAt = requireNotNull(triggerAt),
        knownAt = requireNotNull(knownAt),
        authorityReference = requireNotNull(authorityReference),
        evidenceReference = reference,
        evidenceDigest = digest,
        packRevision = requireNotNull(packRevision),
        reviewData = requireNotNull(reviewData),
    )
}
