// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.web.hasReviewEvidence
import com.openbank.libs.approval.web.verifiedProposer
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.time.Clock

/** An explicit retry is never a new proposal, including folded or repeated header fields. */
internal fun nativeApprovalId(values: List<String>): String {
    val id = values.singleOrNull() ?: approvalConflict()
    if (id.isBlank() || id != id.trim() || ',' in id) approvalConflict()
    return id
}

internal suspend fun ApprovalStore.consumeNativeRetry(
    id: String,
    query: AuthzQuery,
    fingerprint: String,
    identity: SecurityIdentity,
    clock: Clock,
) {
    val maker = verifiedProposer(identity, clock)
    val row = find(id) ?: approvalConflict()
    if (!ApprovalTenant.visible(row, VerifiedTenant.from(identity))) approvalConflict()
    val checker = row.decidedBy?.trim()
    val bound = row.id == id &&
        row.satisfies(query.action, query.resource?.id, query.principal.id, fingerprint) &&
        row.makerActorKind == MakerActorKind.HUMAN &&
        row.makerPersonId == maker.person &&
        !checker.isNullOrBlank() &&
        !checker.equals(row.makerId.trim(), ignoreCase = true)
    if (!bound || !row.hasReviewEvidence()) approvalConflict()

    // markExecuted is the atomic claim. The row can expire or be consumed after find.
    val claimed = try {
        markExecuted(id)
    } catch (_: InvalidApprovalStateException) {
        approvalConflict()
    }
    if (claimed != row.copy(status = ApprovalStatus.EXECUTED)) approvalConflict()
}

// Use one opaque response for pending, expired, unknown and mismatched approvals.
internal fun approvalConflict(): Nothing = throw WebApplicationException(
    Response.status(Response.Status.CONFLICT)
        .entity(mapOf("status" to "APPROVAL_CONFLICT"))
        .type(MediaType.APPLICATION_JSON)
        .header("Cache-Control", "no-store")
        .build(),
)

internal suspend fun ApprovalStore.consumeLegacyRetry(
    id: String,
    query: AuthzQuery,
    fingerprint: String,
    identity: SecurityIdentity,
): Boolean {
    val approval = find(id)
    if (approval != null && !ApprovalTenant.visible(approval, VerifiedTenant.from(identity))) return false
    return approval.satisfies(query.action, query.resource?.id, query.principal.id, fingerprint) &&
        NativeFourEyes.matchesVerifiedMaker(approval, identity) &&
        markExecuted(id) != null
}
