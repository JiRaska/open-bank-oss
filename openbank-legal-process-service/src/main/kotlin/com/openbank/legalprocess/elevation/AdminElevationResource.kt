// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

internal data class ElevationRequestBody
@JsonCreator
constructor(
    @JsonProperty("reason") val reason: String?,
    @JsonProperty("ticketRef") val ticketRef: String?,
    @JsonProperty("roles") val roles: List<String>?,
    @JsonProperty("access") val access: String?,
)

internal data class ElevationConfig(
    val enabled: Boolean,
    val requireApproval: Boolean,
    val ttlMinutes: Long,
    val elevatableRoles: List<String>,
)

/**
 * ADR-0406: an ADMIN takes over named legal roles for a fixed TTL, with a reason and a ticket.
 *
 * Two independent gates: `rest.rego` (`legal.admin-elevation.*`: human ADMIN only, machines vetoed)
 * and the code below, which fails closed in order: flag on, verified human staff token, ROLE_ADMIN.
 */
@Path("/api/v1/admin-elevations")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(ROLE_ADMIN)
internal class AdminElevationResource(
    private val settings: AdminElevationSettings,
    private val store: PostgresAdminElevationStore,
    private val identity: SecurityIdentity,
) {
    @GET
    @Path("/config")
    @Authorize(action = "legal.admin-elevation.config.inspect")
    fun config(): Response {
        human()
        return private(
            Response.ok(
                ElevationConfig(
                    settings.enabled,
                    settings.requireApproval,
                    settings.ttl.toMinutes(),
                    ELEVATABLE_ROLES.toList(),
                ),
            ),
        )
    }

    @GET
    @Path("/current")
    @Authorize(action = "legal.admin-elevation.current.inspect")
    fun current(): Response {
        val subject = admin()
        return private(store.current(subject)?.let { Response.ok(it) } ?: Response.noContent())
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.admin-elevation.request")
    fun request(body: ElevationRequestBody?): Response {
        val subject = admin()
        val request = try {
            ElevationRequest.validate(body?.reason, body?.ticketRef, body?.roles, body?.access)
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message, e)
        }
        return conflictAware {
            Response.status(
                Response.Status.CREATED,
            ).entity(store.request(subject, request, settings.requireApproval, settings.ttl))
        }
    }

    @POST
    @Path("/current/end")
    @Authorize(action = "legal.admin-elevation.end")
    fun end(): Response {
        val subject = admin()
        return private(Response.ok(store.end(subject) ?: throw NotFoundException()))
    }

    @POST
    @Path("/{elevationId}/approve")
    @Authorize(action = "legal.admin-elevation.approve")
    fun approve(@PathParam("elevationId") id: UUID): Response {
        val approver = admin()
        if (!settings.requireApproval) throw NotFoundException()
        return conflictAware {
            try {
                Response.ok(store.approve(id, approver, settings.ttl))
            } catch (e: NoSuchElementException) {
                throw NotFoundException(e)
            }
        }
    }

    private fun human() {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) throw ForbiddenException()
    }

    private fun admin(): String {
        if (!settings.enabled) throw ForbiddenException()
        human()
        return elevationSubject(identity) ?: throw ForbiddenException()
    }

    private fun conflictAware(run: () -> Response.ResponseBuilder): Response = try {
        private(run())
    } catch (e: ElevationConflictException) {
        private(Response.status(Response.Status.CONFLICT).entity(mapOf("error" to e.message)))
    }

    private fun private(builder: Response.ResponseBuilder): Response =
        builder.header("Cache-Control", "no-store").build()
}
