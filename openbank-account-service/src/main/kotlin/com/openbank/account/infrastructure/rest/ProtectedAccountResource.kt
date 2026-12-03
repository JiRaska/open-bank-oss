// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.SameMakerCheckerException
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import org.eclipse.microprofile.openapi.annotations.Operation
import org.jboss.resteasy.reactive.RestResponse
import java.time.LocalDate
import java.util.UUID

/**
 * Back-office intake for Czech protected accounts (o.s.ř. §304c–§304e). Staff-only and human-only:
 * the debtor's request and the court's notice reach the bank through branch / data-box channels
 * and are keyed in by legal operations; no customer-edge route and no machine caller exists.
 *
 * Designation exempts the account's funds from general enforcement, so it is maker-checker:
 * a legal officer PROPOSES the account and a legal approver — never the same identity — APPROVES
 * it, and the court notice that may unlock an enforcement exception is recorded by intake or
 * counsel, never by either of them. Roles follow ADR-0397's legal-operations vocabulary. Generic operator roles are not enough.
 */
@Path("/api/v1/protected-account-requests")
@Produces(MediaType.APPLICATION_JSON)
class ProtectedAccountResource(private val service: ProtectedAccountService, private val identity: SecurityIdentity) {

    @POST
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER)
    @Authorize(action = "account.protected.request")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record a debtor's protected-account request")
    suspend fun create(body: CreateProtectedAccountRequest?): RestResponse<ProtectedAccountRequestResponse> {
        val actor = humanActor()
        val req = requireNotNull(body) { "request body is required" }
        val partyId = requireNotNull(req.partyId) { "partyId is required" }
        val requestedOn = parseDate(req.requestedOn, "requestedOn")
        if (req.courtNotice != null) requireNoticeRecorder()
        val notice = req.courtNotice?.toDomain(actor)
        val created = service.request(partyId, requestedOn, notice)
        return RestResponse.status(RestResponse.Status.CREATED, created.toResponse())
    }

    @GET
    @Path("/{id}")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, Roles.COMPLIANCE, Roles.AUDITOR)
    @Authorize(action = "account.protected.read", resource = "#id")
    @Operation(summary = "Read a protected-account request")
    suspend fun get(@PathParam("id") id: UUID): ProtectedAccountRequestResponse = service.get(id).toResponse()

    @POST
    @Path("/{id}/court-notice")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_COUNSEL)
    @Authorize(action = "account.protected.notice", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record the court's §304d(3) notice for a held request")
    suspend fun courtNotice(@PathParam("id") id: UUID, body: CourtNoticeDto?): ProtectedAccountRequestResponse {
        val actor = humanActor()
        requireNoticeRecorder()
        val notice = requireNotNull(body) { "request body is required" }.toDomain(actor)
        return service.recordCourtNotice(id, notice).toResponse()
    }

    @POST
    @Path("/{id}/establish")
    @RolesAllowed(LEGAL_OFFICER)
    @Authorize(action = "account.protected.propose", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Maker: propose the debtor's account as the protected account")
    suspend fun propose(
        @PathParam("id") id: UUID,
        body: EstablishProtectedAccountRequest?,
    ): ProtectedAccountRequestResponse {
        val maker = humanActor()
        val accountId = requireNotNull(body?.accountId) { "accountId is required" }
        return service.proposeEstablishment(id, accountId, maker).toResponse()
    }

    @POST
    @Path("/{id}/establish/approve")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.establish", resource = "#id")
    @Operation(summary = "Checker: approve the proposed account and establish the protected account")
    suspend fun approve(@PathParam("id") id: UUID): ProtectedAccountRequestResponse =
        service.approveEstablishment(id, humanActor()).toResponse()

    /**
     * The court notice (and any account it designates) is the evidence that unlocks an enforcement
     * exception, so only intake or counsel may record it — never the officer who will propose.
     * The domain additionally refuses a maker or checker who is the recorder.
     */
    private fun requireNoticeRecorder() {
        if (!identity.hasRole(LEGAL_INTAKE) && !identity.hasRole(LEGAL_COUNSEL)) {
            throw ForbiddenException("a court notice is recorded by legal intake or counsel only")
        }
    }

    /** Interactive staff token only — a machine principal never acts here, whatever its roles. */
    private fun humanActor(): String {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) {
            throw ForbiddenException("protected-account actions require an interactive staff identity")
        }
        return identity.principal.name
    }

    companion object {
        // ADR-0397 legal-operations roles (staff realms only).
        const val LEGAL_INTAKE = "ROLE_LEGAL_INTAKE"
        const val LEGAL_OFFICER = "ROLE_LEGAL_OFFICER"
        const val LEGAL_APPROVER = "ROLE_LEGAL_APPROVER"
        const val LEGAL_COUNSEL = "ROLE_LEGAL_COUNSEL"
    }
}

/** Four-eyes refused (recorder / maker / checker overlap): answered as 403. */
@Provider
class SameMakerCheckerExceptionMapper : ExceptionMapper<SameMakerCheckerException> {
    override fun toResponse(exception: SameMakerCheckerException): Response = Response.status(Response.Status.FORBIDDEN)
        .entity(
            mapOf(
                "code" to "FOUR_EYES_SAME_IDENTITY",
                "message" to "recorder, proposer and approver must be different identities",
            ),
        )
        .type(MediaType.APPLICATION_JSON)
        .build()
}

data class CreateProtectedAccountRequest(
    val partyId: UUID? = null,
    val requestedOn: String? = null,
    val courtNotice: CourtNoticeDto? = null,
)

data class CourtNoticeDto(
    val reference: String? = null,
    val receivedOn: String? = null,
    val designatedAccountId: UUID? = null,
    val sourceMessageId: String? = null,
) {
    fun toDomain(recordedBy: String) = CourtNotice(
        reference = requireNotNull(reference) { "courtNotice.reference is required" },
        receivedOn = parseDate(receivedOn, "courtNotice.receivedOn"),
        designatedAccountId = designatedAccountId,
        recordedBy = recordedBy,
        sourceMessageId = requireNotNull(sourceMessageId) { "courtNotice.sourceMessageId is required" },
    )
}

data class EstablishProtectedAccountRequest(val accountId: UUID? = null)

data class ProtectedAccountRequestResponse(
    val id: UUID,
    val partyId: UUID,
    val status: String,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val courtNoticeReference: String?,
    val courtNoticeReceivedOn: LocalDate?,
    val courtNoticeLate: Boolean,
    val accountId: UUID?,
    val establishedOn: LocalDate?,
    val establishedLate: Boolean,
    val duplicateOfAccountId: UUID?,
    val courtsNotifyBy: LocalDate?,
    val escalationReason: String?,
    val proposedAccountId: UUID?,
    val proposedBy: String?,
    val approvedBy: String?,
    val courtNoticeRecordedBy: String?,
    val courtNoticeSourceMessageId: String?,
    val courtNoticeDesignatedAccountId: UUID?,
    val enforcementExceptionApplied: Boolean,
)

private fun parseDate(value: String?, field: String): LocalDate {
    val raw = requireNotNull(value) { "$field is required" }
    return requireNotNull(runCatching { LocalDate.parse(raw) }.getOrNull()) { "$field must be an ISO local date" }
}

private fun ProtectedAccountRequest.toResponse() = ProtectedAccountRequestResponse(
    id = id,
    partyId = partyId,
    status = status.name,
    requestedOn = requestedOn,
    dueBy = dueBy,
    operationalDueBy = operationalDueBy,
    courtNoticeReference = courtNotice?.reference,
    courtNoticeReceivedOn = courtNotice?.receivedOn,
    courtNoticeLate = courtNoticeLate,
    accountId = accountId,
    establishedOn = establishedOn,
    establishedLate = establishedLate,
    duplicateOfAccountId = duplicateOfAccountId,
    courtsNotifyBy = courtsNotifyBy,
    escalationReason = escalation?.reason?.name,
    proposedAccountId = proposedAccountId,
    proposedBy = proposedBy,
    approvedBy = approvedBy,
    courtNoticeRecordedBy = courtNotice?.recordedBy,
    courtNoticeSourceMessageId = courtNotice?.sourceMessageId,
    courtNoticeDesignatedAccountId = courtNotice?.designatedAccountId,
    enforcementExceptionApplied = enforcementExceptionApplied,
)
