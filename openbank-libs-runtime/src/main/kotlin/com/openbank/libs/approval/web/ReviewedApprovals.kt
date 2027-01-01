// SPDX-License-Identifier: Apache-2.0
package com.openbank.libs.approval.web

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.hasCutSummary
import com.openbank.libs.authz.ApprovalTenant
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken

/** The reviewer can supply a disposition and the exact service-issued binding only. */
data class ReviewedDisposition(
    val approve: Boolean?,
    val requestFingerprint: String,
    val action: String,
    val createdAt: String,
)

/**
 * The immutable row is service-local. Review never sends the maker's command or person identifier
 * to a client. Only the original maker may retry that command under its native policy.
 */
class ReviewedApprovals(private val store: ApprovalStore, private vararg val actions: String) {
    suspend fun inspect(id: String, identity: SecurityIdentity): Response {
        val row = pending(id, identity)
        return Response.ok(
            mapOf(
                "approval" to row.toApprovalResponse(),
                "requestFingerprint" to row.requestFingerprint,
                "dispositionOnly" to true,
            ),
        ).header("Cache-Control", "private, no-store").build()
    }

    suspend fun decide(id: String, request: ReviewedDisposition?, identity: SecurityIdentity): Response {
        val approve = request?.approve ?: throw BadRequestException("an explicit decision is required")
        val row = pending(id, identity)
        row.checkDisposition(request)

        // All binding fields are immutable. The store owns the single PENDING -> terminal CAS
        // and repeats the account and verified person checks inside the transition.
        val result = store.decideByPerson(id, identity.principal.name, StaffIdentities.personOf(identity), approve)
            ?: throw NotFoundException()
        return Response.ok(result.toApprovalResponse()).header("Cache-Control", "private, no-store").build()
    }

    private suspend fun pending(id: String, identity: SecurityIdentity): PendingApproval {
        val person = verifiedChecker(identity)
        val row = store.find(id) ?: throw NotFoundException()
        if (row.id != id || row.action !in actions || row.status != ApprovalStatus.PENDING) {
            throw ClientErrorException(Response.Status.CONFLICT)
        }
        ApprovalTenant.checkAccess(row, identity)
        row.requireIndependentStaff(identity.principal.name, person)
        row.requireReviewEvidence()
        return row
    }
}

internal fun PendingApproval.requireIndependentStaff(checker: String, checkerPerson: String) {
    if (makerActorKind != MakerActorKind.HUMAN || makerPersonId.isNullOrBlank() || makerId.isBlank()) {
        throw ForbiddenException()
    }
    if (
        checker.isBlank() ||
        makerPersonId?.trim().equals(checkerPerson, ignoreCase = true) ||
        makerId.trim().equals(checker.trim(), ignoreCase = true)
    ) {
        throw ForbiddenException()
    }
}

internal fun PendingApproval.requireReviewEvidence() {
    if (!hasReviewEvidence()) throw ClientErrorException(Response.Status.CONFLICT)
}

internal fun PendingApproval.hasReviewEvidence(): Boolean {
    val evidence = summary ?: return false
    val bound = !requestFingerprint.isNullOrBlank() && !hasCutSummary() && !evidence.contains("***")
    val matches = evidence.startsWith("action=$action endpoint=") &&
        evidence.contains(" resource=${resourceId ?: "-"} args=")
    return bound && matches
}

internal fun verifiedChecker(identity: SecurityIdentity): String {
    val subject = identity.principal as? JsonWebToken ?: throw ForbiddenException()
    val staff = StaffIdentities.from(subject)
    if (!ServiceAccountIdentity.isInteractiveHumanToken(subject) || !staff.strongAuth || staff.person == null) {
        throw ForbiddenException()
    }
    return staff.person.orEmpty()
}

private fun PendingApproval.checkDisposition(request: ReviewedDisposition) {
    if (
        action != request.action ||
        createdAt.toString() != request.createdAt ||
        requestFingerprint != request.requestFingerprint
    ) {
        throw ClientErrorException(Response.Status.CONFLICT)
    }
}
