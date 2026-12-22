// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.infrastructure.rest

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import com.openbank.tax.application.usecase.StatutoryReturnHistoryService
import com.openbank.tax.application.usecase.StatutoryReturnService
import com.openbank.tax.domain.returns.ReturnEvent
import com.openbank.tax.domain.returns.ReturnHistoryCursor
import com.openbank.tax.domain.returns.ReturnHistoryFilter
import com.openbank.tax.domain.returns.ReturnStatus
import com.openbank.tax.domain.returns.attestedArtefact
import com.openbank.tax.domain.returns.timeline
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The statutory-return REGISTER for the regulatory-reporting officer: a filterable, paged history
 * of every revision, the correction chain of one return, its audit timeline, and the exact
 * attested artefact. Read-only; same gate as every other statutory-return read.
 */
@Path("/api/v1/statutory-returns")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "StatutoryReturn", description = "Catalogue-defined regulatory returns (ADR-0336)")
class StatutoryReturnHistoryResource(
    private val service: StatutoryReturnService,
    private val register: StatutoryReturnHistoryService,
) {

    @GET
    @Path("/history")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, Roles.COMPLIANCE)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(summary = "Filterable, cursor-paged register of statutory-return revisions, newest assembly first")
    @Suppress("LongParameterList")
    suspend fun history(
        @QueryParam("catalogueId") catalogueId: String?,
        @QueryParam("returnCode") returnCode: String?,
        @QueryParam("entityId") entityId: String?,
        @QueryParam("status") status: List<String>?,
        @QueryParam("periodFrom") periodFrom: String?,
        @QueryParam("periodTo") periodTo: String?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
        @QueryParam("cursor") cursor: String?,
    ): Response {
        val filter = ReturnHistoryFilter(
            catalogueId = catalogueId?.takeIf { it.isNotBlank() },
            returnCode = returnCode?.takeIf { it.isNotBlank() },
            entityId = entityId?.takeIf { it.isNotBlank() },
            statuses = status.orEmpty().flatMap { it.split(',') }.filter { it.isNotBlank() }
                .map { parseStatus(it.trim()) }.toSet(),
            periodFrom = periodFrom?.takeIf { it.isNotBlank() }?.let { parseDate("periodFrom", it) },
            periodTo = periodTo?.takeIf { it.isNotBlank() }?.let { parseDate("periodTo", it) },
        )
        val page = register.page(filter, cursor?.takeIf { it.isNotBlank() }?.let(::decodeCursor), limit)
        return Response.ok(
            CursorPage(
                data = page.returns.map { it.toResponse() },
                pagination = PageInfo(
                    limit = limit,
                    hasNextPage = page.next != null,
                    nextCursor = page.next?.let(::encodeCursor),
                ),
            ),
        ).build()
    }

    @GET
    @Path("/{id}/revisions")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, Roles.COMPLIANCE)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(summary = "Every revision of the same return, entity and period — the correction chain, oldest first")
    suspend fun revisions(@PathParam("id") id: String): Response =
        Response.ok(register.revisionsOf(parseUuid(id)).map { it.toResponse() }).build()

    @GET
    @Path("/{id}/timeline")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, Roles.COMPLIANCE)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(summary = "Audit trail of one revision: who assembled, approved, submitted and recorded the answer")
    suspend fun timeline(@PathParam("id") id: String): Response =
        Response.ok(service.get(parseUuid(id)).timeline().map { it.toResponse() }).build()

    @GET
    @Path("/{id}/artefact")
    @Produces(MediaType.TEXT_PLAIN)
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, Roles.COMPLIANCE)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(
        summary = "The attested canonical content of a revision; its SHA-256 equals contentHash (X-Content-SHA256)",
    )
    suspend fun artefact(@PathParam("id") id: String): Response {
        val revision = service.get(parseUuid(id))
        val name = "${revision.returnCode}_${revision.entityId}_${revision.period.label}_r${revision.revision}.txt"
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return Response.ok(revision.attestedArtefact(), "text/plain; charset=utf-8")
            .header("Content-Disposition", "attachment; filename=\"$name\"")
            .header("X-Content-SHA256", revision.contentHash)
            .build()
    }

    private fun parseStatus(value: String): ReturnStatus =
        ReturnStatus.entries.firstOrNull { it.name == value.uppercase() }
            ?: throw IllegalArgumentException(
                "status must be one of ${ReturnStatus.entries.joinToString()} (got '$value')",
            )

    private fun parseDate(name: String, value: String): LocalDate = runCatching { LocalDate.parse(value) }
        .getOrElse { throw IllegalArgumentException("$name must be an ISO date (got '$value')") }

    private fun parseUuid(value: String): UUID = runCatching { UUID.fromString(value) }.getOrNull()
        ?: throw WebApplicationException("id must be a UUID (got '$value')", Response.Status.BAD_REQUEST)
}

data class ReturnEventResponse(val kind: String, val actor: String, val at: String, val detail: String?)

private fun ReturnEvent.toResponse() = ReturnEventResponse(kind.name, actor, at.toString(), detail)

internal fun encodeCursor(cursor: ReturnHistoryCursor): String =
    CursorEncoder.encode("${cursor.assembledAt}|${cursor.id}")

internal fun decodeCursor(value: String): ReturnHistoryCursor {
    val parts = runCatching { CursorEncoder.decode(value) }.getOrNull()?.split('|')
    val parsed = parts?.takeIf { it.size == 2 }?.let {
        runCatching { ReturnHistoryCursor(Instant.parse(it[0]), UUID.fromString(it[1])) }.getOrNull()
    }
    return requireNotNull(parsed) { "cursor is not a cursor this endpoint issued" }
}
