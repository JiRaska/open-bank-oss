// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.rest

import com.openbank.libs.domain.error.NotFound
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.application.RegimeEvaluationPage
import com.openbank.operationalresilience.application.RegimeEvaluationService
import com.openbank.operationalresilience.domain.ActivationProposalRecord
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivationIntent
import com.openbank.operationalresilience.domain.RegimeEvaluator
import com.openbank.operationalresilience.infrastructure.pack.PublishedRegimePack
import com.openbank.operationalresilience.infrastructure.pack.RegimeSignatureVerifier
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeActivationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationSource
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimePackStore
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeSnapshotStore
import com.openbank.operationalresilience.infrastructure.persistence.SignedRegimeSnapshot
import com.openbank.operationalresilience.infrastructure.persistence.StoredRegimeSnapshot
import io.quarkus.security.Authenticated
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import java.time.Instant
import java.util.UUID

/** Complete scope is always in the path and the server applies the policy before accessing the database. */
@ApplicationScoped
@Authenticated
@Path("/api/v1/entities/{entityId}/establishments/{establishmentId}/arrangements/{arrangementId}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class RegimeResource(
    private val authorization: RegimeAuthorization,
    private val activations: PgRegimeActivationStore,
    private val packs: PgRegimePackStore,
    private val snapshots: PgRegimeSnapshotStore,
    source: PgRegimeEvaluationSource,
    evaluations: PgRegimeEvaluationStore,
    verifier: RegimeSignatureVerifier,
) {
    private val evaluationService =
        RegimeEvaluationService(authorization, source, evaluations, RegimeEvaluator(verifier))

    @POST
    @Path("/regime-packs")
    suspend fun publish(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        request: PublishedRegimePack,
    ): PublishedRegimePack {
        val scope = EvaluationScope(entityId, establishmentId, arrangementId)
        val staff = authorization.requireAllowed(scope, "publish")
        return packs.publish(request, scope, staff)
    }

    @GET
    @Path("/regime-packs/{regimeId}/versions/{version}")
    suspend fun pack(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("regimeId") regimeId: String,
        @PathParam("version") version: Int,
    ): PublishedRegimePack {
        authorization.requireAllowed(EvaluationScope(entityId, establishmentId, arrangementId), "read")
        return packs.findPack(regimeId, version) ?: throw NotFound("Regime pack not found")
    }

    @POST
    @Path("/regime-packs/{regimeId}/activation-proposals")
    suspend fun propose(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("regimeId") regimeId: String,
        @HeaderParam("Idempotency-Key") key: String?,
        request: ActivationRequest,
    ): ActivationProposalRecord {
        val scope = EvaluationScope(entityId, establishmentId, arrangementId)
        val staff = authorization.requireAllowed(scope, "propose")
        val intent = RegimeActivationIntent(
            scope, regimeId, request.version, request.envelopeHash, request.expectedScopeRevision,
            request.effectiveFrom, request.effectiveUntil, request.reason, request.rollbackOf,
        )
        return activations.propose(intent, requireNotNull(key) { "Idempotency-Key is required" }, staff)
    }

    @POST
    @Path("/regime-packs/{regimeId}/activation-proposals/{proposalId}/approvals")
    suspend fun approve(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("regimeId") regimeId: String,
        @PathParam("proposalId") proposalId: UUID,
        request: ActivationTransition,
    ): ActivationProposalRecord {
        val scope = EvaluationScope(entityId, establishmentId, arrangementId)
        val staff = authorization.requireAllowed(scope, "approve")
        return activations.approve(scope, regimeId, proposalId, request.expectedRevision, staff)
    }

    @POST
    @Path("/regime-packs/{regimeId}/activation-proposals/{proposalId}/activations")
    suspend fun activate(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("regimeId") regimeId: String,
        @PathParam("proposalId") proposalId: UUID,
        request: ActivationTransition,
    ): ActivationProposalRecord {
        val scope = EvaluationScope(entityId, establishmentId, arrangementId)
        val staff = authorization.requireAllowed(scope, "activate")
        return activations.activate(scope, regimeId, proposalId, request.expectedRevision, staff)
    }

    @POST
    @Path("/regime-fact-snapshots")
    suspend fun publishSnapshot(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        request: SignedRegimeSnapshot,
    ): StoredRegimeSnapshot {
        val scope = EvaluationScope(entityId, establishmentId, arrangementId)
        val staff = authorization.requireAllowed(scope, "publish")
        return snapshots.publish(scope, request, staff)
    }

    @POST
    @Path("/regime-evaluations")
    suspend fun evaluate(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        request: EvaluationRequest,
    ): RecordedRegimeEvaluation =
        evaluationService.evaluate(EvaluationScope(entityId, establishmentId, arrangementId), request.snapshotId)

    @GET
    @Path("/regime-evaluations")
    suspend fun listEvaluations(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
        @QueryParam("after") after: UUID?,
    ): RegimeEvaluationPage =
        evaluationService.list(EvaluationScope(entityId, establishmentId, arrangementId), limit, after)

    @GET
    @Path("/regime-evaluations/{evaluationId}")
    suspend fun evaluation(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("evaluationId") evaluationId: UUID,
    ): RecordedRegimeEvaluation =
        evaluationService.read(EvaluationScope(entityId, establishmentId, arrangementId), evaluationId)
            ?: throw NotFound("Regime evaluation not found")
}

data class EvaluationRequest(val snapshotId: String)

data class ActivationTransition(val expectedRevision: Int)

data class ActivationRequest(
    val version: Int,
    val envelopeHash: String,
    val expectedScopeRevision: Long,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val reason: String,
    val rollbackOf: UUID? = null,
)
