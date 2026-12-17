// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.openbank.agent.application.CreditOfficerService
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import java.util.UUID

@Path("/agent/credit-officer")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_COMPLIANCE", "ROLE_CREDIT_RISK", "ROLE_LENDING_OFFICER")
class CreditOfficerResource {
    @Inject lateinit var service: CreditOfficerService

    @Inject lateinit var identity: SecurityIdentity

    data class GenerateRequest(val model: String? = null)
    data class FeedbackRequest(val action: String?, val editedMemo: String? = null)

    @GET
    @Path("/capability")
    fun capability(): CreditOfficerService.Capability = service.capability()

    @POST
    @Path("/{applicationId}/briefs")
    fun generate(@PathParam("applicationId") applicationId: String, request: GenerateRequest): Response {
        val id = uuid(applicationId) ?: return badRequest("applicationId must be a UUID")
        return try {
            Response.status(Response.Status.CREATED)
                .entity(runBlocking { service.generate(id, request.model?.trim(), identity.principal.name) }).build()
        } catch (e: CreditOfficerService.ModelUnavailableException) {
            Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(mapOf("error" to e.message)).build()
        } catch (e: IllegalArgumentException) {
            badRequest(e.message ?: "brief was rejected")
        }
    }

    @GET
    @Path("/briefs/{briefId}")
    fun brief(@PathParam("briefId") briefId: String): Response {
        val id = uuid(briefId) ?: return notFound()
        return runBlocking { service.get(id) }?.let { Response.ok(it).build() } ?: notFound()
    }

    @GET
    @Path("/applications/{applicationId}/briefs/latest")
    fun latest(@PathParam("applicationId") applicationId: String): Response {
        val id = uuid(applicationId) ?: return badRequest("applicationId must be a UUID")
        return runBlocking { service.latest(id) }?.let { Response.ok(it).build() } ?: notFound()
    }

    @POST
    @Path("/briefs/{briefId}/feedback")
    fun feedback(@PathParam("briefId") briefId: String, request: FeedbackRequest): Response {
        val id = uuid(briefId) ?: return notFound()
        if (request.action == null) return badRequest("action is required")
        return try {
            runBlocking { service.feedback(id, request.action, request.editedMemo, identity.principal.name) }
                ?.let { Response.ok(it).build() } ?: notFound()
        } catch (e: IllegalArgumentException) {
            badRequest(e.message ?: "feedback was rejected")
        }
    }

    private fun uuid(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()
    private fun notFound(): Response = Response.status(Response.Status.NOT_FOUND).entity(
        mapOf(
            "error" to "brief not found",
        ),
    ).build()
    private fun badRequest(message: String): Response = Response.status(Response.Status.BAD_REQUEST)
        .entity(mapOf("error" to message)).build()
}
