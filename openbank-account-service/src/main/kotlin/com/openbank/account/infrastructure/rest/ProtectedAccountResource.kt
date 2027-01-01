// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.overdueOn
import com.openbank.account.application.usecase.CourtNoticeInput
import com.openbank.account.application.usecase.ProtectedAccountRedesignationService
import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.account.application.usecase.ProtectedAccountWithdrawalService
import com.openbank.account.domain.model.protectedaccount.DebtorRequestForm
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.StaffActor
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.RemoteAdminElevation
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
import com.openbank.libs.security.Roles
import io.quarkus.logging.Log
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.openapi.annotations.Operation
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Back-office intake for Czech protected accounts (o.s.ř. §304c–§304e). Staff-only and human-only:
 * the debtor's request and the court's notice reach the bank through branch / data-box channels
 * and are keyed in by legal operations; no machine may call any route of this resource. The one
 * machine that reads anything about protected accounts is customer-edge, and only the status of
 * one party, through [PartyProtectionResource].
 *
 * Opening a protected account is maker-checker across the ADR-0397 legal-operations roles: intake or counsel
 * records the court notice, a legal officer proposes the opening, a legal approver — a third
 * identity — approves or rejects it. Front-line staff (operator, supervisor) serve the client who
 * asked for the account: they read requests, file them and record the client's withdrawal. The
 * court notice (evidence) and every decision stay with the legal roles.
 */
@Path("/api/v1/protected-account-requests")
@Produces(MediaType.APPLICATION_JSON)
// TooManyFunctions: one endpoint per statutory step of ONE aggregate, sharing the private
// idempotent `mutate`; a second class on the same root path would split that guard.
@Suppress("TooManyFunctions")
class ProtectedAccountResource(
    private val service: ProtectedAccountService,
    private val withdrawals: ProtectedAccountWithdrawalService,
    private val redesignations: ProtectedAccountRedesignationService,
    private val identity: SecurityIdentity,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {

    @POST
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, Roles.OPERATOR, Roles.SUPERVISOR)
    @Authorize(action = "account.protected.request")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record a debtor's protected-account request")
    suspend fun create(
        body: CreateProtectedAccountRequest?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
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
        return mutate(idempotencyKey, ROOT, req, Response.Status.CREATED.statusCode) { actor ->
            service.request(form, req.courtNotice?.toInput(), actor)
        }
    }

    /**
     * The back-office work list. Same roles and same human-only rule as the detail read; every
     * item is a strict subset of what [get] returns for that request (no debtor name, no court
     * notice contents, no identities), plus the computed `overdue` flag.
     */
    @GET
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, Roles.COMPLIANCE, Roles.AUDITOR)
    @Authorize(action = "account.protected.queue")
    @Operation(summary = "List protected-account requests (paged, filter by status / overdue)")
    suspend fun list(
        @QueryParam("status") status: String?,
        @QueryParam("overdue") overdue: String?,
        @QueryParam("page") page: Int?,
        @QueryParam("size") size: Int?,
    ): ProtectedAccountRequestListResponse {
        identity.humanActor()
        val statusFilter = status?.let { raw ->
            requireNotNull(ProtectedAccountRequestStatus.entries.firstOrNull { it.name == raw }) {
                "status must be one of ${ProtectedAccountRequestStatus.entries.joinToString()}"
            }
        }
        val overdueFilter = overdue?.let {
            require(it == "true" || it == "false") { "overdue must be true or false" }
            it.toBoolean()
        }
        val result = redesignations.list(statusFilter, overdueFilter, page ?: 0, size ?: DEFAULT_PAGE_SIZE)
        return ProtectedAccountRequestListResponse(
            items = result.items.map { it.toSummary(it.overdueOn(result.today)) },
            page = result.page,
            size = result.size,
            hasMore = result.hasMore,
        )
    }

    @POST
    @Path("/{id}/redesignation")
    @RolesAllowed(LEGAL_OFFICER)
    @Authorize(action = "account.protected.redesignationRequest", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "§304c(4): record the bank's call on the debtor to designate a new enforced account")
    suspend fun requestRedesignation(
        @PathParam("id") id: UUID,
        body: RedesignationRequestDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val req = requireNotNull(body) { "request body is required" }
        val letter = requireNotNull(req.letterReference) { "letterReference is required" }
        val requestedOn = parseDate(req.requestedOn, "requestedOn")
        return mutate(idempotencyKey, "$ROOT/$id/redesignation", body) { actor ->
            redesignations.requestRedesignation(id, actor, letter, requestedOn)
        }
    }

    @POST
    @Path("/{id}/redesignation/designation")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER)
    @Authorize(action = "account.protected.redesignate", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Maker: record the debtor's signed designation of a new enforced account")
    suspend fun recordDesignation(
        @PathParam("id") id: UUID,
        body: DesignationDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val req = requireNotNull(body) { "request body is required" }
        val accountId = requireNotNull(req.accountId) { "accountId is required" }
        val document = requireNotNull(req.documentReference) { "documentReference is required" }
        return mutate(idempotencyKey, "$ROOT/$id/redesignation/designation", body) { actor ->
            redesignations.recordDesignation(id, actor, accountId, document)
        }
    }

    @POST
    @Path("/{id}/redesignation/confirm")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.redesignationDecide", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Checker: confirm the designation; the enforced account switches")
    suspend fun confirmDesignation(
        @PathParam("id") id: UUID,
        body: RedesignationDecisionDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val req = requireNotNull(body) { "request body is required" }
        val expectedVersion = req.requireExpectedVersion()
        return mutate(idempotencyKey, "$ROOT/$id/redesignation/confirm", body = req) { actor ->
            redesignations.decideDesignation(
                id,
                actor,
                confirm = true,
                reason = null,
                expectedVersion = expectedVersion,
            )
        }
    }

    @POST
    @Path("/{id}/redesignation/reject")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.redesignationDecide", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Checker: reject the designation with a reason; the call stays open")
    suspend fun rejectDesignation(
        @PathParam("id") id: UUID,
        body: RedesignationDecisionDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val req = requireNotNull(body) { "request body is required" }
        val expectedVersion = req.requireExpectedVersion()
        val reason = requireNotNull(req.reason) { "reason is required" }
        return mutate(idempotencyKey, "$ROOT/$id/redesignation/reject", body = req) { actor ->
            redesignations.decideDesignation(
                id,
                actor,
                confirm = false,
                reason = reason,
                expectedVersion = expectedVersion,
            )
        }
    }

    @GET
    @Path("/{id}")
    @RolesAllowed(
        LEGAL_INTAKE,
        LEGAL_OFFICER,
        LEGAL_APPROVER,
        LEGAL_COUNSEL,
        Roles.COMPLIANCE,
        Roles.AUDITOR,
        Roles.OPERATOR,
        Roles.SUPERVISOR,
    )
    @Authorize(action = "account.protected.read", resource = "#id")
    @Operation(summary = "Read a protected-account request")
    suspend fun get(@PathParam("id") id: UUID): ProtectedAccountRequestResponse {
        val actor = identity.humanActor()
        val request = service.get(id)
        // Front-line staff read without relationship scoping (as with account.read), so every
        // successful read leaves an access line: who read which request. Ids only, no PII.
        Log.infof("protected-account read: request=%s actor=%s", id, actor)
        return request.toResponse()
    }

    @POST
    @Path("/{id}/court-notice")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_COUNSEL)
    @Authorize(action = "account.protected.notice", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record the court's §304d(3) notice for a held request")
    suspend fun courtNotice(
        @PathParam("id") id: UUID,
        body: CourtNoticeDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        identity.requireNoticeRecorder()
        val input = requireNotNull(body) { "request body is required" }.toInput()
        return mutate(idempotencyKey, "$ROOT/$id/court-notice", body) { actor ->
            service.recordCourtNotice(id, input, actor)
        }
    }

    @POST
    @Path("/{id}/proposal")
    @RolesAllowed(LEGAL_OFFICER)
    @Authorize(action = "account.protected.propose", resource = "#id")
    @Operation(summary = "Maker: propose opening the protected account")
    suspend fun propose(@PathParam("id") id: UUID, @HeaderParam("Idempotency-Key") idempotencyKey: String?): Response =
        mutate(idempotencyKey, "$ROOT/$id/proposal") { actor ->
            service.proposeOpening(id, actor)
        }

    @POST
    @Path("/{id}/proposal/approve")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.establish", resource = "#id")
    @Operation(summary = "Checker: approve the proposal and open the protected account")
    suspend fun approve(@PathParam("id") id: UUID, @HeaderParam("Idempotency-Key") idempotencyKey: String?): Response =
        mutate(idempotencyKey, "$ROOT/$id/proposal/approve") { actor ->
            service.approveOpening(id, actor)
        }

    @POST
    @Path("/{id}/proposal/reject")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.establish", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Checker: reject the proposal with a reason; the request returns to READY")
    suspend fun reject(
        @PathParam("id") id: UUID,
        body: ReasonDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val reason = requireNotNull(body?.reason) { "reason is required" }
        return mutate(idempotencyKey, "$ROOT/$id/proposal/reject", body) { actor ->
            service.reject(id, actor, reason)
        }
    }

    @POST
    @Path("/{id}/withdrawal")
    @RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, Roles.OPERATOR, Roles.SUPERVISOR)
    @Authorize(action = "account.protected.withdraw", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Record the debtor's signed withdrawal; a second identity must confirm it")
    suspend fun requestWithdrawal(
        @PathParam("id") id: UUID,
        body: WithdrawalDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val reason = requireNotNull(body?.reason) { "reason is required" }
        val document = requireNotNull(body?.documentReference) { "documentReference is required" }
        return mutate(idempotencyKey, "$ROOT/$id/withdrawal", body) { actor ->
            withdrawals.requestWithdrawal(id, actor, reason, document)
        }
    }

    @POST
    @Path("/{id}/withdrawal/confirm")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.withdrawDecide", resource = "#id")
    @Operation(summary = "Second identity: confirm the pending withdrawal; the request ends")
    suspend fun confirmWithdrawal(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response = mutate(idempotencyKey, "$ROOT/$id/withdrawal/confirm") { actor ->
        withdrawals.decideWithdrawal(id, actor, confirm = true)
    }

    @POST
    @Path("/{id}/withdrawal/decline")
    @RolesAllowed(LEGAL_APPROVER)
    @Authorize(action = "account.protected.withdrawDecide", resource = "#id")
    @Operation(summary = "Second identity: decline the pending withdrawal; the request continues")
    suspend fun declineWithdrawal(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response = mutate(idempotencyKey, "$ROOT/$id/withdrawal/decline") { actor ->
        withdrawals.decideWithdrawal(id, actor, confirm = false)
    }

    private suspend fun mutate(
        idempotencyKey: String?,
        path: String,
        body: Any? = null,
        status: Int = Response.Status.OK.statusCode,
        action: suspend (StaffActor) -> ProtectedAccountRequest,
    ): Response {
        val actor = identity.staffActor()
        val key = requireNotNull(idempotencyKey) { "Idempotency-Key header is required" }
        require(key.isNotBlank()) { "Idempotency-Key header is required" }
        val scope = IdempotencyScope("account-protected", actor.username)
        val hash = RequestFingerprints.of(objectMapper, "POST", path, body)
        when (
            val reserved = idempotencyStore.reserve(
                scope,
                key,
                hash,
                IdempotencyStore.DEFAULT_IN_FLIGHT_TTL_SECONDS,
            )
        ) {
            is ReserveResult.Replay -> return Response.status(reserved.record.statusCode)
                .entity(reserved.record.responseBody)
                .type(MediaType.APPLICATION_JSON)
                .header("X-Idempotency-Replayed", "true")
                .build()

            ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()

            ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()

            ReserveResult.Reserved -> Unit
        }
        var processed = false
        val result = try {
            action(actor).also { processed = true }
        } finally {
            if (!processed) {
                withContext(NonCancellable) {
                    runCatching { idempotencyStore.release(scope, key, hash) }
                        .onFailure { Log.warn("Failed to release protected-account reservation", it) }
                }
            }
        }
        val payload = objectMapper.writeValueAsString(result.toResponse())
        idempotencyStore.save(scope, key, hash, status, payload, IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS)
        return Response.status(status).entity(payload).type(MediaType.APPLICATION_JSON).build()
    }

    companion object {
        private const val ROOT = "/api/v1/protected-account-requests"
        private const val DEFAULT_PAGE_SIZE = 50

        // ADR-0397 legal-operations roles (staff realms only).
        const val LEGAL_INTAKE = "ROLE_LEGAL_INTAKE"
        const val LEGAL_OFFICER = "ROLE_LEGAL_OFFICER"
        const val LEGAL_APPROVER = "ROLE_LEGAL_APPROVER"
        const val LEGAL_COUNSEL = "ROLE_LEGAL_COUNSEL"
    }
}

/**
 * The court notice is the evidence that makes the bank's duty arise, so only intake or counsel
 * record it — never the officer who proposes, and never front-line staff. The domain also refuses recorder == maker/checker.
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

/** [humanActor] with the token `sub` that a two-person rule compares; a token without one changes nothing. */
private fun SecurityIdentity.staffActor(): StaffActor {
    val username = humanActor()
    val subject = RemoteAdminElevation.subject(this)
        ?: throw ForbiddenException("protected-account actions require a token that names its subject")
    return StaffActor(username, subject)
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

data class RedesignationRequestDto(val letterReference: String? = null, val requestedOn: String? = null)

data class DesignationDto(val accountId: UUID? = null, val documentReference: String? = null)

data class RedesignationDecisionDto(val expectedVersion: JsonNode? = null, val reason: String? = null) {
    fun requireExpectedVersion(): Long {
        val node = requireNotNull(expectedVersion) { "expectedVersion is required" }
        require(node.isIntegralNumber && node.canConvertToLong() && node.longValue() >= 0) {
            "expectedVersion must be a nonnegative 64-bit integer"
        }
        return node.longValue()
    }
}

data class RedesignationResponse(
    val reviewVersion: Long,
    val status: String,
    val requestedBy: String,
    val requestedOn: LocalDate,
    val letterReference: String,
    val dueBy: LocalDate,
    val deadlineBasis: String,
    val designatedAccountId: UUID?,
    val designatedBy: String?,
    val designationDocumentReference: String?,
    val lastRejectionBy: String?,
    val lastRejectionReason: String?,
    val confirmedBy: String?,
    val previousEnforcedAccountId: UUID?,
    val completedOn: LocalDate?,
    val escalated: Boolean,
)

/** Work-list item: a strict subset of [ProtectedAccountRequestResponse] plus the computed flag. */
data class ProtectedAccountRequestSummary(
    val id: UUID,
    val partyId: UUID,
    val status: String,
    val requestedOn: LocalDate,
    val dueBy: LocalDate,
    val operationalDueBy: LocalDate,
    val accountId: UUID?,
    val establishedOn: LocalDate?,
    val escalationReason: String?,
    val withdrawalPending: Boolean,
    val redesignationStatus: String?,
    val redesignationDueBy: LocalDate?,
    val overdue: Boolean,
)

data class ProtectedAccountRequestListResponse(
    val items: List<ProtectedAccountRequestSummary>,
    val page: Int,
    val size: Int,
    val hasMore: Boolean,
)

data class ReasonDto(val reason: String? = null)

data class WithdrawalDto(val reason: String? = null, val documentReference: String? = null)

data class ProtectedAccountRequestResponse(
    val id: UUID,
    val partyId: UUID,
    val status: String,
    val declaredNoOtherProtectedAccount: Boolean,
    val enforcedAccountId: UUID?,
    /** Username of the staff member who filed the request; null when it was filed before V45. */
    val requestedBy: String?,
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
    /** §304c(4): the current re-designation cycle, absent until the bank first calls on the debtor. */
    val redesignation: RedesignationResponse? = null,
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
    requestedBy = requestedBy,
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
    redesignation = redesignation?.let { r ->
        val designation = r.designation ?: r.completion?.designation
        RedesignationResponse(
            reviewVersion = version,
            status = r.status.name,
            requestedBy = r.requestedBy,
            requestedOn = r.requestedOn,
            letterReference = r.letterReference,
            dueBy = r.dueBy,
            deadlineBasis = r.deadlineBasis,
            designatedAccountId = designation?.accountId,
            designatedBy = designation?.by,
            designationDocumentReference = designation?.documentReference,
            lastRejectionBy = r.lastRejection?.by,
            lastRejectionReason = r.lastRejection?.reason,
            confirmedBy = r.completion?.confirmedBy,
            previousEnforcedAccountId = r.completion?.previousEnforcedAccountId,
            completedOn = r.completion?.completedOn,
            escalated = r.escalatedAt != null,
        )
    },
)

private fun ProtectedAccountRequest.toSummary(overdue: Boolean) = ProtectedAccountRequestSummary(
    id = id,
    partyId = partyId,
    status = status.name,
    requestedOn = requestedOn,
    dueBy = dueBy,
    operationalDueBy = operationalDueBy,
    accountId = accountId,
    establishedOn = establishedOn,
    escalationReason = escalation?.reason?.name,
    withdrawalPending = pendingWithdrawal != null,
    redesignationStatus = redesignation?.status?.name,
    redesignationDueBy = redesignation?.dueBy,
    overdue = overdue,
)
