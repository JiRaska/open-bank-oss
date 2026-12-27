// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.Authenticated
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

internal data class ElevationUseBody
@JsonCreator
constructor(
    @JsonProperty("subject") val subject: String?,
    @JsonProperty("method") val method: String?,
    @JsonProperty("path") val path: String?,
)

/**
 * What a calling service needs to elevate one request; never the reason or the ticket, and never the
 * restricted scope: tipping-off data stays closed outside this service (ADR-0406 D7).
 */
internal data class LiveElevation(
    val id: UUID,
    val subject: String,
    val roles: List<String>,
    val access: ElevationAccess,
    val expiresAt: java.time.Instant,
) {
    companion object {
        fun of(e: AdminElevation) = LiveElevation(e.id, e.subject, e.roles, e.access, e.expiresAt!!)
    }
}

/**
 * ADR-0406 slice 2: account-service and balance-service verify an admin's elevation against THIS
 * record, never against anything the client sent. Two machine calls, each identity-pinned here and
 * in `legal_process_rest_ext.rego` (machine_named) to exactly the services that host elevated
 * legal actions:
 *  - `GET /live?subject=` answers the live elevation for a verified `sub`, or 404;
 *  - `POST /{id}/uses` admits and chains one request made under it (the same linearised
 *    check-and-audit as an in-process use), or answers 409 when the id is unknown, belongs to
 *    another admin, has ended or has expired.
 * Flag off here ⇒ 404 for both, so no other service can elevate either.
 */
@Path("/api/v1/internal/admin-elevations")
@Produces(MediaType.APPLICATION_JSON)
@Authenticated
internal class AdminElevationVerificationResource(
    private val settings: AdminElevationSettings,
    private val store: PostgresAdminElevationStore,
    private val identity: SecurityIdentity,
    private val metrics: AdminElevationMetrics,
) {
    @GET
    @Path("/live")
    @Authorize(action = "legal.admin-elevation.live.verify")
    fun live(@QueryParam("subject") subject: String?): Response {
        caller()
        val sub = requireSubject(subject)
        if (!settings.enabled) return noStore(Response.status(Response.Status.NOT_FOUND))
        val live = store.live(sub) ?: return noStore(Response.status(Response.Status.NOT_FOUND))
        return noStore(Response.ok(LiveElevation.of(live)))
    }

    @POST
    @Path("/{elevationId}/uses")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.admin-elevation.use.record")
    fun use(@PathParam("elevationId") id: UUID, body: ElevationUseBody?): Response {
        val service = caller()
        val sub = requireSubject(body?.subject)
        val method = body?.method?.takeIf { METHOD.matches(it) } ?: throw BadRequestException("method is required")
        val path = body.path?.takeIf { it.isNotBlank() && it.length <= MAX_PATH && it.none(Char::isISOControl) }
            ?: throw BadRequestException("path is required")
        if (!settings.enabled) return noStore(Response.status(Response.Status.NOT_FOUND))
        val admitted = store.recordRemoteUse(id, sub, service, method, path)
            ?: return noStore(Response.status(Response.Status.CONFLICT))
        metrics.admitted(admitted.access)
        // A use in account or balance under a restricted scope raises the same critical alert.
        if (admitted.restrictedGranted()) metrics.restrictedAdmitted()
        return noStore(Response.ok(LiveElevation.of(admitted)))
    }

    /** The calling service's short name; anything but the pinned clients is a 403. */
    private fun caller(): String = CALLERS.entries.firstOrNull { (principal, _) ->
        ServiceAccountIdentity.isPrincipal(identity, principal)
    }?.value ?: throw ForbiddenException()

    private fun requireSubject(subject: String?): String =
        subject?.takeIf { it.isNotBlank() && it.length <= MAX_SUBJECT && it.none(Char::isISOControl) }
            ?: throw BadRequestException("subject is required")

    private fun noStore(builder: Response.ResponseBuilder): Response =
        builder.header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff").build()

    private companion object {
        /** Keep in sync with legal_process_rest_ext.rego `admin_elevation_verifiers`. */
        val CALLERS = mapOf(
            "service-account-openbank-account" to "account-service",
            "service-account-openbank-balance" to "balance-service",
        )
        val METHOD = Regex("^(GET|HEAD|POST|PUT|PATCH|DELETE)$")
        const val MAX_PATH = 400
        const val MAX_SUBJECT = 256
    }
}
