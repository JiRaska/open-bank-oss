// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.rest

import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.authz.Principal
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.security.StaffIdentities
import com.openbank.operationalresilience.infrastructure.security.EntityGrantAdministration
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant
import java.util.UUID

data class EntityGrantRequest(
    val personId: String,
    val entityId: String,
    val validFrom: Instant,
    val expiresAt: Instant,
    val reason: String,
)

data class EntityGrantProposalResponse(val id: UUID)

@Path("/api/v1/entity-access-grants")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_ADMIN")
class EntityGrantAdminResource(
    private val identity: SecurityIdentity,
    private val pdp: PolicyDecisionPoint,
    private val administration: EntityGrantAdministration,
) {
    @POST
    @Path("/proposals")
    suspend fun propose(request: EntityGrantRequest): Response {
        val actor = authorize("propose")
        val id = administration.propose(
            actor,
            request.personId,
            request.entityId,
            request.validFrom,
            request.expiresAt,
            request.reason,
        )
        return Response.status(Response.Status.CREATED).entity(EntityGrantProposalResponse(id))
            .header("Cache-Control", "no-store").build()
    }

    @POST
    @Path("/proposals/{id}/approve")
    suspend fun approve(@PathParam("id") id: UUID): Response {
        administration.approve(authorize("approve"), id)
        return Response.noContent().header("Cache-Control", "no-store").build()
    }

    @POST
    @Path("/{id}/revoke")
    suspend fun revoke(@PathParam("id") id: UUID): Response {
        administration.revoke(authorize("revoke"), id)
        return Response.noContent().header("Cache-Control", "no-store").build()
    }

    private suspend fun authorize(action: String): com.openbank.libs.governance.StaffIdentity {
        val jwt = (identity.principal as? JsonWebToken)
            ?.takeIf { !identity.isAnonymous && ServiceAccountIdentity.isHumanStaff(identity) }
        val staff = StaffIdentities.from(jwt)
        val person = staff.person?.takeIf { staff.strongAuth && identity.hasRole("ROLE_ADMIN") }
            ?: throw AccessDenied()
        val principal = Principal(
            requireNotNull(jwt).subject,
            "HUMAN",
            identity.roles.sorted(),
            mapOf("person_id" to person),
            serviceAccount = false,
        )
        val decision = pdp.allow(
            AuthzQuery(
                principal,
                "operationalResilienceGrant.$action",
                attributes =
                mapOf("strong_auth" to staff.strongAuth),
            ),
        )
        if (!decision.allow) throw AccessDenied()
        return staff
    }
}
