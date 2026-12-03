// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.CourtNoticeInput
import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.account.application.usecase.ProtectedAccountWithdrawalService
import com.openbank.account.domain.model.protectedaccount.CourtNoticeUnverifiedException
import com.openbank.account.domain.model.protectedaccount.DebtorRequestForm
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
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Back-office intake for Czech protected accounts (o.s.ř. §304c–§304e). Staff-only and human-only:
 * the debtor's request and the court's notice reach the bank through branch / data-box channels
 * and are keyed in by legal operations; no customer-edge route and no machine caller exists.
 *
 * Opening a protected account is maker-checker across the legal-operations roles proposed in PR #17943: intake or counsel
 * records the court notice, a legal officer proposes the opening, a legal approver — a third
 * identity — approves or rejects it. Generic operator roles are not enough.
 */
@Path("/api/v1/protected-account-requests")
@Produces(MediaType.APPLICATION_JSON)
class ProtectedAccountResource(
    private val service: ProtectedAccountService,
    private val withdrawals: ProtectedAccountWithdrawalService,
    private val identity: SecurityIdentity,
) {

    @POST
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER)
    @Authorize(action = "account.protected.request")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record a debtor's protected-account request")
    suspend fun create(body: CreateProtectedAccountRequest?): RestResponse<ProtectedAccountRequestResponse> {
        val actor = identity.humanActor()
        val req = requireNotNull(body) { "request body is required" }
        val form = DebtorRequestForm(
            partyId = requireNotNull(req.partyId) { "partyId is required" },
            debtorLegalName = requireNotNull(req.debtorLegalName) { "debtorLegalName is required" },
            declaredNoOtherProtectedAccount = requireNotNull(req.declaredNoOtherProtectedAccount) {
                "declaredNoOtherProtectedAccount is required"
            },
            requestedOn = parseDate(req.requestedOn, "requestedOn"),
            enforcedAccountId = req.enforcedAccountId,
        )
        if (req.courtNotice != null) identity.requireNoticeRecorder()
        val created = service.request(form, req.courtNotice?.toInput(), actor)
        return RestResponse.status(RestResponse.Status.CREATED, created.toResponse())
    }

    @GET
    @Path("/{id}")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, Roles.COMPLIANCE, Roles.AUDITOR)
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
        val actor = identity.humanActor()
        identity.requireNoticeRecorder()
        val input = requireNotNull(body) { "request body is required" }.toInput()
        return service.recordCourtNotice(id, input, actor).toResponse()
    }

    @POST
    @Path("/{id}/proposal")
    @RolesAllowed(LEGAL_OFFICER)
    @Authorize(action = "account.protected.propose", resource = "#id")
    @Operation(summary = "Maker: propose opening the protected account")
    suspend fun propose(@PathParam("id") id: UUID): ProtectedAccountRequestResponse =
        service.proposeOpening(id, identity.humanActor()).toResponse()

    @POST
    @Path("/{id}/proposal/approve")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.establish", resource = "#id")
    @Operation(summary = "Checker: approve the proposal and open the protected account")
    suspend fun approve(@PathParam("id") id: UUID): ProtectedAccountRequestResponse =
        service.approveOpening(id, identity.humanActor()).toResponse()

    @POST
    @Path("/{id}/proposal/reject")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.establish", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Checker: reject the proposal with a reason; the request returns to READY")
    suspend fun reject(@PathParam("id") id: UUID, body: ReasonDto?): ProtectedAccountRequestResponse {
        val reason = requireNotNull(body?.reason) { "reason is required" }
        return service.reject(id, identity.humanActor(), reason).toResponse()
    }

    @POST
    @Path("/{id}/withdrawal")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER)
    @Authorize(action = "account.protected.withdraw", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record the debtor's signed withdrawal; a second identity must confirm it")
    suspend fun requestWithdrawal(@PathParam("id") id: UUID, body: WithdrawalDto?): ProtectedAccountRequestResponse {
        val reason = requireNotNull(body?.reason) { "reason is required" }
        val document = requireNotNull(body?.documentReference) { "documentReference is required" }
        return withdrawals.requestWithdrawal(id, identity.humanActor(), reason, document).toResponse()
    }

    @POST
    @Path("/{id}/withdrawal/confirm")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.withdrawDecide", resource = "#id")
    @Operation(summary = "Second identity: confirm the pending withdrawal; the request ends")
    suspend fun confirmWithdrawal(@PathParam("id") id: UUID): ProtectedAccountRequestResponse =
        withdrawals.decideWithdrawal(id, identity.humanActor(), confirm = true).toResponse()

    @POST
    @Path("/{id}/withdrawal/decline")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.withdrawDecide", resource = "#id")
    @Operation(summary = "Second identity: decline the pending withdrawal; the request continues")
    suspend fun declineWithdrawal(@PathParam("id") id: UUID): ProtectedAccountRequestResponse =
        withdrawals.decideWithdrawal(id, identity.humanActor(), confirm = false).toResponse()

    companion object {
        // Legal-operations roles proposed in PR #17943 (staff realms only).
        const val LEGAL_INTAKE = "ROLE_LEGAL_INTAKE"
        const val LEGAL_OFFICER = "ROLE_LEGAL_OFFICER"
        const val LEGAL_APPROVER = "ROLE_LEGAL_APPROVER"
        const val LEGAL_COUNSEL = "ROLE_LEGAL_COUNSEL"
    }
}

/**
 * The court notice is the evidence that makes the bank's duty arise, so only intake or counsel
 * record it — never the officer who proposes. The domain also refuses recorder == maker/checker.
 */
private fun SecurityIdentity.requireNoticeRecorder() {
    if (!hasRole(ProtectedAccountResource.LEGAL_INTAKE) && !hasRole(ProtectedAccountResource.LEGAL_COUNSEL)) {
        throw ForbiddenException("a court notice is recorded by legal intake or counsel only")
    }
}

/** Interactive staff token only — a machine principal never acts here, whatever its roles. */
private fun SecurityIdentity.humanActor(): String {
    if (!ServiceAccountIdentity.isHumanStaff(this)) {
        throw ForbiddenException("protected-account actions require an interactive staff identity")
    }
    return principal.name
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

/** The court notice is not matched to a genuine inbound message: 409, not a client syntax error. */
@Provider
class CourtNoticeUnverifiedExceptionMapper : ExceptionMapper<CourtNoticeUnverifiedException> {
    override fun toResponse(exception: CourtNoticeUnverifiedException): Response =
        Response.status(Response.Status.CONFLICT)
            .entity(
                mapOf(
                    "code" to "COURT_NOTICE_UNVERIFIED",
                    "message" to "court notice is not verified against the inbound message store",
                ),
            )
            .type(MediaType.APPLICATION_JSON)
            .build()
}

data class CreateProtectedAccountRequest(
    val partyId: UUID? = null,
    val debtorLegalName: String? = null,
    val declaredNoOtherProtectedAccount: Boolean? = null,
    val requestedOn: String? = null,
    val enforcedAccountId: UUID? = null,
    val courtNotice: CourtNoticeDto? = null,
)

data class CourtNoticeDto(
    val reference: String? = null,
    val receivedOn: String? = null,
    val payerAccount: String? = null,
    val enforcedAccount: String? = null,
    val sourceMessageId: String? = null,
) {
    fun toInput() = CourtNoticeInput(
        reference = requireNotNull(reference) { "courtNotice.reference is required" },
        receivedOn = parseDate(receivedOn, "courtNotice.receivedOn"),
        payerAccount = requireNotNull(payerAccount) { "courtNotice.payerAccount is required" },
        enforcedAccount = requireNotNull(enforcedAccount) { "courtNotice.enforcedAccount is required" },
        sourceMessageId = requireNotNull(sourceMessageId) { "courtNotice.sourceMessageId is required" },
    )
}

data class ReasonDto(val reason: String? = null)

data class WithdrawalDto(val reason: String? = null, val documentReference: String? = null)

data class ProtectedAccountRequestResponse(
    val id: UUID,
    val partyId: UUID,
    val status: String,
    val declaredNoOtherProtectedAccount: Boolean,
    val enforcedAccountId: UUID?,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val courtNoticeReference: String?,
    val courtNoticeReceivedOn: LocalDate?,
    val courtNoticePayerAccount: String?,
    val courtNoticeEnforcedAccount: String?,
    val courtNoticeRecordedBy: String?,
    val courtNoticeSourceMessageId: String?,
    val courtNoticeVerification: String?,
    val courtNoticeLate: Boolean,
    val proposedBy: String?,
    val approvedBy: String?,
    val lastRejectionBy: String?,
    val lastRejectionReason: String?,
    val withdrawalRequestedBy: String?,
    val withdrawalConfirmedBy: String?,
    val withdrawalPending: Boolean,
    val withdrawalReason: String?,
    val withdrawalDocumentReference: String?,
    val openedAccountId: UUID?,
    val accountId: UUID?,
    val establishedOn: LocalDate?,
    val establishedLate: Boolean,
    val duplicateOfAccountId: UUID?,
    val duplicateDiscoveredAt: Instant?,
    val courtsNotifyBy: LocalDate?,
    val escalationReason: String?,
)

private fun parseDate(value: String?, field: String): LocalDate {
    val raw = requireNotNull(value) { "$field is required" }
    return requireNotNull(runCatching { LocalDate.parse(raw) }.getOrNull()) { "$field must be an ISO local date" }
}

private fun ProtectedAccountRequest.toResponse() = ProtectedAccountRequestResponse(
    id = id,
    partyId = partyId,
    status = status.name,
    declaredNoOtherProtectedAccount = declaredNoOtherProtectedAccount,
    enforcedAccountId = enforcedAccountId,
    requestedOn = requestedOn,
    dueBy = dueBy,
    operationalDueBy = operationalDueBy,
    courtNoticeReference = courtNotice?.reference,
    courtNoticeReceivedOn = courtNotice?.receivedOn,
    courtNoticePayerAccount = courtNotice?.payerAccount,
    courtNoticeEnforcedAccount = courtNotice?.enforcedAccount,
    courtNoticeRecordedBy = courtNotice?.recordedBy,
    courtNoticeSourceMessageId = courtNotice?.sourceMessageId,
    courtNoticeVerification = courtNotice?.verification?.name,
    courtNoticeLate = courtNoticeLate,
    proposedBy = proposedBy,
    approvedBy = approvedBy,
    lastRejectionBy = lastRejection?.by,
    lastRejectionReason = lastRejection?.reason,
    withdrawalRequestedBy = withdrawal?.requestedBy ?: pendingWithdrawal?.by,
    withdrawalConfirmedBy = withdrawal?.confirmedBy,
    withdrawalPending = pendingWithdrawal != null,
    withdrawalReason = withdrawal?.reason ?: pendingWithdrawal?.reason,
    withdrawalDocumentReference = withdrawal?.documentReference ?: pendingWithdrawal?.documentReference,
    openedAccountId = openedAccountId,
    accountId = accountId,
    establishedOn = establishedOn,
    establishedLate = establishedLate,
    duplicateOfAccountId = duplicateOfAccountId,
    duplicateDiscoveredAt = duplicateDiscoveredAt,
    courtsNotifyBy = courtsNotifyBy,
    escalationReason = escalation?.reason?.name,
)
