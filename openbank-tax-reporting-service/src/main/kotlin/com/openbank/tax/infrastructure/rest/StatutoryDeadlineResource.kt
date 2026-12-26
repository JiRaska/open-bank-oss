// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import com.openbank.tax.application.usecase.DeadlineStatus
import com.openbank.tax.application.usecase.ReturnBreach
import com.openbank.tax.application.usecase.StatutoryDeadlineService
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag

/** The statutory deadline check. Read-only; same gate as every other statutory-return read. */
@Path("/api/v1/statutory-returns")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "StatutoryReturn", description = "Catalogue-defined regulatory returns (ADR-0336)")
class StatutoryDeadlineResource(private val service: StatutoryDeadlineService) {

    @GET
    @Path("/breaches")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(
        summary = "Returns past their statutory deadline without a submitted revision, including never-assembled ones",
    )
    suspend fun breaches(): Response = Response.ok(service.breaches().map { it.toResponse() }).build()

    @GET
    @Path("/deadline-status")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN, Roles.COMPLIANCE)
    @Authorize(action = "tax.statutory-return.inspect")
    @Operation(
        summary = "Missed deadlines as far as the declared configuration reaches, and the returns it could not judge",
    )
    suspend fun deadlineStatus(): Response = Response.ok(service.deadlineStatus().toResponse()).build()
}

data class ReturnBreachResponse(
    val catalogueId: String,
    val returnCode: String,
    val entityId: String,
    val period: String,
    val dueDate: String,
    val kind: String,
)

data class UncheckedReturnResponse(val catalogueId: String, val returnCode: String, val reason: String)

/** [complete] is false while any return is in [unchecked]: [breaches] is then not the whole list. */
data class DeadlineStatusResponse(
    val complete: Boolean,
    val breaches: List<ReturnBreachResponse>,
    val unchecked: List<UncheckedReturnResponse>,
)

private fun DeadlineStatus.toResponse() = DeadlineStatusResponse(
    complete = unchecked.isEmpty(),
    breaches = breaches.map { it.toResponse() },
    unchecked = unchecked.map { UncheckedReturnResponse(it.catalogueId, it.returnCode, it.reason.name) },
)

private fun ReturnBreach.toResponse() =
    ReturnBreachResponse(catalogueId, returnCode, entityId, period, dueDate.toString(), kind.name)
