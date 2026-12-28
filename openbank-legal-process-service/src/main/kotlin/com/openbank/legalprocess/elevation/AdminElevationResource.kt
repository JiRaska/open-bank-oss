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
    @JsonProperty("restricted") val restricted: Boolean? = null,
    @JsonProperty("caseId") val caseId: UUID? = null,
)

/** What the approver confirms having read: the restricted flag and the exact case (ADR-0406 D7). */
internal data class ElevationApprovalBody
@JsonCreator
constructor(
    @JsonProperty("restricted") val restricted: Boolean?,
    @JsonProperty("caseId") val caseId: UUID? = null,
)

internal data class ElevationConfig(
    val enabled: Boolean,
    val requireApproval: Boolean,
    val ttlMinutes: Long,
    val elevatableRoles: List<String>,
    val restrictedTtlMinutes: Long,
    /** Always true: restricted access needs a second person in every environment (ADR-0406 D7). */
    val restrictedRequiresApproval: Boolean = true,
)

/** A pending elevation as the approver inbox shows it; `requestedByCaller` binds to `sub`. */
internal data class PendingElevation(
    val id: UUID,
    val subject: String,
    /** Display only, as the requester's token named them then; null on rows written before V16. */
    val username: String?,
    val roles: List<String>,
    val access: ElevationAccess,
    val reason: String,
    val ticketRef: String,
    val requestedAt: java.time.Instant,
    val requestedByCaller: Boolean,
    /** Tipping-off access only to the case named below (ADR-0406 D7). */
    val restricted: Boolean,
    val caseId: UUID?,
) {
    companion object {
        fun of(e: AdminElevation, caller: String) = PendingElevation(
            e.id,
            e.subject,
            e.username,
            e.roles,
            e.access,
            e.reason,
            e.ticketRef,
            e.requestedAt,
            e.subject == caller,
            e.restricted,
            e.restrictedCaseId,
        )
    }
}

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
        return noStore(
            Response.ok(
                ElevationConfig(
                    settings.enabled,
                    settings.requireApproval,
                    settings.ttl.toMinutes(),
                    ELEVATABLE_ROLES.toList(),
                    settings.ttlFor(restricted = true).toMinutes(),
                ),
            ),
        )
    }

    @GET
    @Path("/current")
    @Authorize(action = "legal.admin-elevation.current.inspect")
    fun current(): Response {
        val subject = admin()
        return noStore(store.current(subject)?.let { Response.ok(it) } ?: Response.noContent())
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.admin-elevation.request")
    fun request(body: ElevationRequestBody?): Response {
        val subject = admin()
        val request = try {
            ElevationRequest.validate(
                body?.reason,
                body?.ticketRef,
                body?.roles,
                body?.access,
                body?.restricted,
                body?.caseId,
            )
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message, e)
        }
        return conflictAware {
            Response.status(
                Response.Status.CREATED,
            ).entity(
                store.request(
                    subject,
                    request,
                    settings.approvalRequired(request.restricted),
                    settings.ttlFor(request.restricted),
                    elevationUsername(identity),
                ),
            )
        }
    }

    @POST
    @Path("/current/end")
    @Authorize(action = "legal.admin-elevation.end")
    fun end(): Response {
        val subject = admin()
        return noStore(Response.ok(store.end(subject) ?: throw NotFoundException()))
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Path("/{elevationId}/approve")
    @Authorize(action = "legal.admin-elevation.approve")
    fun approve(@PathParam("elevationId") id: UUID, body: ElevationApprovalBody?): Response {
        val approver = admin()
        return conflictAware {
            try {
                Response.ok(store.approve(id, approver, settings, body?.restricted == true, body?.caseId))
            } catch (e: NoSuchElementException) {
                throw NotFoundException(e)
            }
        }
    }

    /**
     * The approver inbox (ADR-0406 D6, slice 2): every pending elevation, each marked with whether
     * the caller requested it, so the UI can withhold the decision buttons. The server refuses a
     * self-decision regardless ([approve], [reject]).
     */
    @GET
    @Path("/pending")
    @Authorize(action = "legal.admin-elevation.pending.browse")
    fun pending(): Response {
        val caller = admin()
        val pending = store.pending(settings.approvalRequired(restricted = false))
        return noStore(Response.ok(pending.map { PendingElevation.of(it, caller) }))
    }

    @POST
    @Path("/{elevationId}/reject")
    @Authorize(action = "legal.admin-elevation.reject")
    fun reject(@PathParam("elevationId") id: UUID): Response {
        val rejector = admin()
        return conflictAware {
            try {
                Response.ok(store.reject(id, rejector, settings.approvalRequired(restricted = false)))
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
        noStore(run())
    } catch (e: ElevationConflictException) {
        noStore(Response.status(Response.Status.CONFLICT).entity(mapOf("error" to e.message)))
    }
}

private fun noStore(builder: Response.ResponseBuilder): Response = builder.header("Cache-Control", "no-store").build()
