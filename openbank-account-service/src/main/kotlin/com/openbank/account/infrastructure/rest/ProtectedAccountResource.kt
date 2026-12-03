// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProtectedAccountService
import com.openbank.account.domain.model.protectedaccount.CourtNotice
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import org.jboss.resteasy.reactive.RestResponse
import java.time.LocalDate
import java.util.UUID

/**
 * Back-office intake for Czech protected accounts (o.s.ř. §304c–§304e). Staff-only: the debtor's
 * request and the court's notice reach the bank through branch / data-box channels and are keyed
 * in by an operator; no customer-edge route exists.
 */
@Path("/api/v1/protected-account-requests")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class ProtectedAccountResource(private val service: ProtectedAccountService) {

    @POST
    @RolesAllowed(Roles.OPERATOR)
    @Authorize(action = "account.create")
    @Operation(summary = "Record a debtor's protected-account request")
    suspend fun create(body: CreateProtectedAccountRequest?): RestResponse<ProtectedAccountRequestResponse> {
        val req = requireNotNull(body) { "request body is required" }
        val partyId = requireNotNull(req.partyId) { "partyId is required" }
        val requestedOn = parseDate(req.requestedOn, "requestedOn")
        val notice = req.courtNotice?.toDomain()
        val created = service.request(partyId, requestedOn, notice)
        return RestResponse.status(RestResponse.Status.CREATED, created.toResponse())
    }

    @GET
    @Path("/{id}")
    @RolesAllowed(Roles.OPERATOR, Roles.COMPLIANCE, Roles.AUDITOR)
    @Authorize(action = "account.read", resource = "#id")
    @Operation(summary = "Read a protected-account request")
    suspend fun get(@PathParam("id") id: UUID): ProtectedAccountRequestResponse = service.get(id).toResponse()

    @POST
    @Path("/{id}/court-notice")
    @RolesAllowed(Roles.OPERATOR)
    @Authorize(action = "account.update", resource = "#id")
    @Operation(summary = "Record the court's §304d(3) notice for a held request")
    suspend fun courtNotice(@PathParam("id") id: UUID, body: CourtNoticeDto?): ProtectedAccountRequestResponse {
        val notice = requireNotNull(body) { "request body is required" }.toDomain()
        return service.recordCourtNotice(id, notice).toResponse()
    }

    @POST
    @Path("/{id}/establish")
    @RolesAllowed(Roles.OPERATOR)
    @Authorize(action = "account.update", resource = "#id")
    @Operation(summary = "Designate the debtor's account as the protected account")
    suspend fun establish(@PathParam("id") id: UUID, body: EstablishProtectedAccountRequest?): ProtectedAccountRequestResponse {
        val accountId = requireNotNull(body?.accountId) { "accountId is required" }
        return service.establish(id, accountId).toResponse()
    }
}

data class CreateProtectedAccountRequest(
    val partyId: UUID? = null,
    val requestedOn: String? = null,
    val courtNotice: CourtNoticeDto? = null,
)

data class CourtNoticeDto(val reference: String? = null, val receivedOn: String? = null) {
    fun toDomain() = CourtNotice(
        reference = requireNotNull(reference) { "courtNotice.reference is required" },
        receivedOn = parseDate(receivedOn, "courtNotice.receivedOn"),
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
)
