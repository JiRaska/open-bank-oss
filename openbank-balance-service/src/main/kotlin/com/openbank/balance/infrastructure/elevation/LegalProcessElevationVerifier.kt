// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.balance.infrastructure.elevation

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.authz.VerifiedAdminElevation
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.Instant

/**
 * ADR-0406 slice 2: the elevation record lives in legal-process; this service only ever asks it.
 * Uses this service's OWN machine identity (the named `legal-elevation` client, service-account-openbank-balance),
 * which legal-process pins by name — never the inbound admin's token, never a client header.
 */
@RegisterRestClient(configKey = "legal-process-service")
@OidcClientFilter("legal-elevation")
@RegisterProvider(SyntheticTaintClientFilter::class)
@Path("/api/v1/internal/admin-elevations")
@Produces(MediaType.APPLICATION_JSON)
interface LegalProcessElevationClient {
    @GET
    @Path("/live")
    fun live(@QueryParam("subject") subject: String): Uni<LiveElevationDto>

    @POST
    @Path("/{elevationId}/uses")
    @Consumes(MediaType.APPLICATION_JSON)
    fun use(@PathParam("elevationId") id: String, body: ElevationUseDto): Uni<LiveElevationDto>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class LiveElevationDto(
    val id: String? = null,
    val subject: String? = null,
    val roles: List<String>? = null,
    val access: String? = null,
    val expiresAt: Instant? = null,
) {
    fun toVerified(): VerifiedAdminElevation? {
        return VerifiedAdminElevation(
            id ?: return null,
            subject ?: return null,
            roles ?: return null,
            access ?: return null,
            expiresAt ?: return null,
        )
    }
}

data class ElevationUseDto(val subject: String, val method: String, val path: String)

/** The two questions this service asks legal-process. A failed Uni means "could not ask". */
interface AdminElevationVerifier {
    /** The live elevation for [subject]; null when legal-process says there is none (404). */
    fun live(subject: String): Uni<VerifiedAdminElevation?>

    /** True only when legal-process admitted and chained this use; false when it refused. */
    fun admit(elevation: VerifiedAdminElevation, method: String, path: String): Uni<Boolean>
}

@ApplicationScoped
class LegalProcessElevationVerifier(@RestClient private val client: LegalProcessElevationClient) :
    AdminElevationVerifier {
    override fun live(subject: String): Uni<VerifiedAdminElevation?> = client.live(subject)
        .map<VerifiedAdminElevation?> { it.toVerified() }
        .onFailure(::notFound).recoverWithNull()

    override fun admit(elevation: VerifiedAdminElevation, method: String, path: String): Uni<Boolean> =
        client.use(elevation.id, ElevationUseDto(elevation.subject, method, path))
            .map { it.id == elevation.id && it.subject == elevation.subject }
            .onFailure(::refused).recoverWithItem(false)

    private companion object {
        const val NOT_FOUND = 404
        val REFUSED = setOf(403, 404, 409)

        fun notFound(e: Throwable) = (e as? WebApplicationException)?.response?.status == NOT_FOUND

        fun refused(e: Throwable) = (e as? WebApplicationException)?.response?.status in REFUSED
    }
}
