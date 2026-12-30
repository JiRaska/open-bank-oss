// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringOverviewService
import com.openbank.factoring.domain.model.DebtorLimitDecision
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.infrastructure.security.FactoringAuthorize
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant
import java.util.UUID

@Path("/api/v1/factoring")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN")
class DebtorLimitReviewResource @Inject constructor(
    private val reviews: DebtorLimitReviewService,
    private val overview: FactoringOverviewService,
    private val identity: SecurityIdentity,
) {
    @POST
    @Path("/debtor-limits")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @FactoringAuthorize("factoring.proposeDebtorLimit")
    fun propose(request: DebtorLimitRequest, @HeaderParam("Idempotency-Key") key: String?): Response {
        val maker = staff()
        val review = reviews.propose(request.debtorIco, Money(request.creditLimit, "CZK"), requiredKey(key), maker)
        return Response.accepted(review.response(maker)).build()
    }

    @GET
    @Path("/debtor-limit-reviews")
    @FactoringAuthorize("factoring.listDebtorLimitReviews")
    fun pending(): List<LimitReviewResponse> {
        val actor = staff()
        val queue = reviews.pending()
        val used = overview.debtorUsage(queue.map { it.debtorIco })
        return queue.map { it.response(actor, used[it.debtorIco] ?: Money.ZERO) }
    }

    @GET
    @Path("/debtor-limit-reviews/{id}")
    @FactoringAuthorize("factoring.getDebtorLimitReview")
    fun get(@PathParam("id") id: UUID): LimitReviewResponse {
        val actor = staff()
        return reviews.get(id.toString()).response(actor)
    }

    @POST
    @Path("/debtor-limit-reviews/{id}/decision")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @FactoringAuthorize("factoring.decideDebtorLimit")
    fun decide(
        @PathParam("id") id: UUID,
        request: LimitDecisionRequest,
        @HeaderParam("Idempotency-Key") key: String?,
    ): LimitReviewResponse {
        val checker = staff()
        if (!checker.strongAuth) throw ForbiddenException()
        return reviews.decide(
            id.toString(),
            request.decision,
            request.reason,
            requiredKey(key),
            checker,
        ).response(checker)
    }

    private fun staff(): StaffIdentity {
        val jwt = identity.principal as? JsonWebToken
        val subject = jwt?.subject?.takeIf { it.isNotBlank() && it == it.trim() } ?: throw ForbiddenException()
        val actor = StaffIdentities.from(jwt).copy(account = subject)
        if (actor.person == null) throw ForbiddenException()
        return actor
    }

    private fun DebtorLimitReview.response(
        actor: StaffIdentity,
        used: Money = overview.debtorUsage(listOf(debtorIco))[debtorIco] ?: Money.ZERO,
    ): LimitReviewResponse {
        val permitted = identity.hasRole("ROLE_CREDIT_RISK") || identity.hasRole("ROLE_ADMIN")
        return LimitReviewResponse(
            id,
            debtorIco,
            proposedLimit.amount.toPlainString(),
            baselineLimit?.amount?.toPlainString(),
            baselineVersion,
            used.amount.toPlainString(),
            proposedAt,
            expiresAt,
            status,
            permitted &&
                actor.strongAuth &&
                status == DebtorLimitReviewStatus.PENDING &&
                actor.person != proposal.proposerPersonId &&
                actor.account != proposedBy,
        )
    }

    private fun requiredKey(key: String?) = requireNotNull(key) { "Idempotency-Key header is required" }
}

data class LimitDecisionRequest(val decision: DebtorLimitDecision, val reason: String)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class LimitReviewResponse(
    val id: String,
    val debtorIco: String,
    val proposedLimit: String,
    val baselineLimit: String?,
    val baselineVersion: Long,
    val used: String,
    val proposedAt: Instant,
    val expiresAt: Instant,
    val status: DebtorLimitReviewStatus,
    val canDecide: Boolean,
)
