// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.rest

import com.openbank.finrep.application.port.inbound.SupervisorySubmissionUseCase
import com.openbank.finrep.domain.model.SubmissionHistoryFilter
import com.openbank.finrep.domain.model.SubmissionState
import com.openbank.finrep.domain.model.timeline
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.time.LocalDate
import java.util.UUID

/**
 * The read side of the submission register: history with keyset paging, the frozen package
 * document, the audit timeline and the transport attempts. Every route is read-only and open to
 * the reporting officer and the auditor as well as the operator; the lifecycle writes stay in
 * [SupervisorySubmissionResource].
 */
@ApplicationScoped
@Path("/api/v1/finrep/submissions")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(Roles.ADMIN, Roles.OPERATOR, Roles.AUDITOR, Roles.VIEWER, Roles.COMPLIANCE)
class SupervisorySubmissionRegisterResource(private val useCase: SupervisorySubmissionUseCase) {

    @GET
    @Path("/history")
    @RolesAllowed(Roles.ADMIN, Roles.OPERATOR, Roles.AUDITOR, Roles.VIEWER, Roles.COMPLIANCE)
    @Suppress("LongParameterList")
    suspend fun history(
        @QueryParam("templateId") templateId: String?,
        @QueryParam("state") state: List<String>?,
        @QueryParam("periodFrom") periodFrom: String?,
        @QueryParam("periodTo") periodTo: String?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
        @QueryParam("cursor") cursor: String?,
    ): CursorPage<SubmissionResponse> {
        val filter = SubmissionHistoryFilter(
            templateId = templateId?.takeIf { it.isNotBlank() },
            states = state.orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
                .map { value ->
                    SubmissionState.entries.firstOrNull { it.name == value.uppercase() }
                        ?: throw IllegalArgumentException(
                            "state must be one of ${SubmissionState.entries.joinToString()} (got '$value')",
                        )
                }.toSet(),
            periodFrom = periodFrom?.takeIf { it.isNotBlank() }?.let { isoDate("periodFrom", it) },
            periodTo = periodTo?.takeIf { it.isNotBlank() }?.let { isoDate("periodTo", it) },
        )
        val page = useCase.history(filter, cursor?.takeIf { it.isNotBlank() }?.let(::decodeSubmissionCursor), limit)
        return CursorPage(
            data = page.submissions.map { it.toResponse() },
            pagination = PageInfo(
                limit = limit,
                hasNextPage = page.next != null,
                nextCursor = page.next?.let(::encodeSubmissionCursor),
            ),
        )
    }

    /** The frozen package document, byte for byte; its SHA-256 is packageHash (X-Content-SHA256). */
    @GET
    @Path("/{id}/package")
    @Produces(MediaType.TEXT_PLAIN)
    // The figures themselves: the same audience as the FINREP/COREP renders plus the auditor and
    // the reporting officer, never VIEWER, which sees the register's metadata and hash only.
    @RolesAllowed(Roles.ADMIN, Roles.OPERATOR, Roles.AUDITOR, Roles.COMPLIANCE)
    suspend fun packageDocument(@PathParam("id") id: UUID): Response {
        val submission = useCase.get(id)
        val content = submission.packageContent
            ?: throw ResourceNotFoundException("submission $id has no frozen package", "PACKAGE_NOT_FROZEN")
        val k = submission.key
        return Response.ok(content.toByteArray(Charsets.UTF_8), "text/plain; charset=utf-8")
            .header(
                "Content-Disposition",
                "attachment; filename=\"${k.templateId}_${k.referencePeriod}_r${k.revision}.txt\"",
            )
            .header("X-Content-SHA256", submission.packageHash)
            .build()
    }

    /** Audit trail: lifecycle steps and every transport attempt and acknowledgement, in time order. */
    @GET
    @Path("/{id}/timeline")
    @RolesAllowed(Roles.ADMIN, Roles.OPERATOR, Roles.AUDITOR, Roles.VIEWER, Roles.COMPLIANCE)
    suspend fun timeline(@PathParam("id") id: UUID): List<SubmissionEventResponse> =
        useCase.get(id).timeline(useCase.attempts(id)).map {
            SubmissionEventResponse(it.kind, it.actor, it.at, it.detail)
        }

    @GET
    @Path("/{id}/attempts")
    @RolesAllowed(Roles.ADMIN, Roles.OPERATOR, Roles.AUDITOR, Roles.VIEWER, Roles.COMPLIANCE)
    suspend fun attempts(@PathParam("id") id: UUID): List<SubmissionAttemptResponse> =
        useCase.attempts(id).map { it.toResponse() }

    private fun isoDate(name: String, value: String): LocalDate = runCatching { LocalDate.parse(value) }
        .getOrElse { throw IllegalArgumentException("$name must be an ISO date (got '$value')") }
}
