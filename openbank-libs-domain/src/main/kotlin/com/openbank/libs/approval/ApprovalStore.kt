// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval

import java.time.OffsetDateTime

/**
 * Second-approver (maker-checker) record for a money-path action OPA flagged
 * `four_eyes_required` (ADR-0034, ADR-0155, issue #395). The maker's original
 * request is paused — [com.openbank.libs.authz.AuthorizeInterceptor] returns
 * HTTP 202 instead of invoking the annotated method — until a DIFFERENT
 * principal decides this record via the service's own approval-decide
 * endpoint. The maker then retries the original request carrying the approval
 * id (`X-Approval-Id` header); the interceptor lets it proceed exactly once.
 *
 * An approval is bound to the request it was issued for: [PendingApproval.requestFingerprint]
 * is recorded when the maker's request is paused, and only a retry whose fingerprint is equal
 * (same endpoint, same arguments) can consume it. An approval with no fingerprint — one created
 * directly by application code rather than by the interceptor — never satisfies an intercepted
 * request.
 */
enum class ApprovalStatus { PENDING, APPROVED, REJECTED, EXECUTED }

/** Provenance captured at creation, not inferred later from the displayed maker id. */
enum class MakerActorKind { HUMAN, AI_AGENT, SERVICE_ACCOUNT, CUSTOMER_PARTY, UNKNOWN }

data class PendingApproval(
    val id: String,
    val action: String,
    val resourceId: String?,
    val makerId: String,
    val status: ApprovalStatus,
    val createdAt: OffsetDateTime,
    val decidedBy: String? = null,
    val decidedAt: OffsetDateTime? = null,
    /** Hex SHA-256 of the paused request (see [ApprovalRequestBinding]); `null` when unbound. */
    val requestFingerprint: String? = null,
    /** Bounded, human-readable description of the paused request for the checker; `null` when unbound. */
    val summary: String? = null,
    val makerActorKind: MakerActorKind = MakerActorKind.UNKNOWN,
    /**
     * The verified person behind [makerId] ([com.openbank.libs.governance.StaffIdentity.person]);
     * `null` when the token carried none or the store does not keep it.
     */
    val makerPersonId: String? = null,
    /** The verified person behind [decidedBy]; `null` when the token carried none or the store does not return it. */
    val decidedByPersonId: String? = null,
    /**
     * Roles the checker held when deciding, as passed to [ApprovalStore.decideByPersonInRoles]; empty when the
     * endpoint passed none or the store does not keep them. Empty is "not known", never "no role needed".
     */
    val decidedByRoles: Set<String> = emptySet(),
)

/**
 * What a [PendingApproval] is bound to. [fingerprint] is compared for equality on execution;
 * [summary] is informational only and is never used for the comparison.
 */
data class ApprovalRequestBinding(val fingerprint: String, val summary: String?) {
    init {
        require(fingerprint.isNotBlank()) { "fingerprint must not be blank" }
        require(summary == null || summary.length <= MAX_SUMMARY_LENGTH) {
            "summary must be at most $MAX_SUMMARY_LENGTH characters"
        }
    }

    companion object {
        /** Ceiling for any store; the store in use may hold less ([ApprovalStore.maxSummaryLength]). */
        const val MAX_SUMMARY_LENGTH = 8192
    }
}

/**
 * What the checker would be shown for [action] is longer than the store can hold. The approval is not
 * issued: a cut summary would hide part of what the approval binds.
 */
class ApprovalSummaryTooLongException(val action: String, val length: Int, val limit: Int) :
    IllegalStateException(
        "the request for action '$action' is too long to be shown to an approver in full " +
            "($length characters, limit $limit); shorten it",
    )

/**
 * The maker already holds [limit] PENDING approvals for [action]. Bounds how many open records one
 * principal can accumulate; a decided or expired approval frees its slot.
 */
class ApprovalLimitExceededException(val action: String, val limit: Int) :
    IllegalStateException("too many pending approvals for action '$action' (limit $limit); wait for a decision")

/** A principal tried to decide (approve/reject) their own [PendingApproval]. */
class SelfApprovalNotAllowedException(makerId: String) :
    IllegalStateException("principal '$makerId' cannot approve/reject their own request (segregation of duties)")

/**
 * A [PendingApproval] was not in the required status for the attempted transition
 * (code review finding: without this, [ApprovalStore.decide] could re-decide an
 * already-EXECUTED approval, flipping it back to APPROVED and letting the maker
 * replay the original request a second time — the "one-time consumption" contract
 * on [ApprovalStore.markExecuted] was documented but not actually enforced).
 */
class InvalidApprovalStateException(id: String, expected: ApprovalStatus, actual: ApprovalStatus) :
    IllegalStateException("approval '$id' must be $expected for this operation, but is $actual")

interface ApprovalStore {
    /** Longest [ApprovalRequestBinding.summary] this store keeps unchanged. */
    val maxSummaryLength: Int
        get() = DEFAULT_MAX_SUMMARY_LENGTH

    /**
     * Records a new PENDING approval.
     *
     * @param binding the request this approval may later execute; `null` for an approval that
     *   application code decides and consumes itself.
     * @throws ApprovalLimitExceededException when [makerId] already holds the store's configured
     *   maximum of PENDING approvals for [action].
     */
    suspend fun create(
        action: String,
        resourceId: String?,
        makerId: String,
        ttlSeconds: Long = 86400,
        binding: ApprovalRequestBinding? = null,
        makerActorKind: MakerActorKind = MakerActorKind.UNKNOWN,
    ): PendingApproval

    /**
     * [create], also recording the verified person behind [makerId]. The default is for a store that
     * cannot keep a person id: the record then has no [PendingApproval.makerPersonId], which is how a
     * caller sees that the decision will compare accounts only.
     */
    @Suppress("LongParameterList") // the parameters of [create] plus the person
    suspend fun createByPerson(
        action: String,
        resourceId: String?,
        makerId: String,
        makerPersonId: String?,
        ttlSeconds: Long = 86400,
        binding: ApprovalRequestBinding? = null,
        makerActorKind: MakerActorKind = MakerActorKind.UNKNOWN,
    ): PendingApproval = create(action, resourceId, makerId, ttlSeconds, binding, makerActorKind)

    suspend fun find(id: String): PendingApproval?

    /**
     * PENDING approvals, oldest first (FIFO fairness for the checker queue) — the read side of
     * the unified approval inbox (ADR-0227 D2): each service exposes its pending queue over REST
     * and the admin-UI BFF federates them into one supervisor surface. Read-only; deciding stays
     * on the per-service decide endpoint. A store only ever returns, finds and decides the
     * approvals of its own service, even when several services share one backing store.
     */
    suspend fun findPending(limit: Int = 100): List<PendingApproval>

    /**
     * Records a checker's decision. An approval can only ever be decided once: the check of
     * status and maker and the write are one atomic step, so of two concurrent decisions exactly
     * one succeeds and the other gets [InvalidApprovalStateException].
     *
     * @throws SelfApprovalNotAllowedException if [decidedBy] is the original maker —
     *   enforced here, not just by the caller's REST layer, so segregation of duties
     *   holds even if a service's endpoint forgets to re-check it.
     * @throws InvalidApprovalStateException if the approval is not currently PENDING —
     *   prevents re-deciding an already APPROVED/REJECTED/EXECUTED approval, which would
     *   otherwise let a consumed approval be replayed.
     */
    suspend fun decide(id: String, decidedBy: String, approve: Boolean): PendingApproval?

    /**
     * [decide], also refusing with [SelfApprovalNotAllowedException] when the approval records a maker
     * person and it equals [decidedByPersonId]: one person holding two accounts is one pair of eyes.
     * The account comparison always applies as well. The default is for a store that keeps no person id.
     */
    suspend fun decideByPerson(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        approve: Boolean,
    ): PendingApproval? = decide(id, decidedBy, approve)

    /**
     * [decideByPerson], also recording which of the roles that admit a checker this one held, for a caller that
     * checks them again when the approval is used. The default is for a store that cannot keep them: the record
     * then has no [PendingApproval.decidedByRoles], and such a caller must refuse it.
     */
    suspend fun decideByPersonInRoles(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        decidedByRoles: Set<String>,
        approve: Boolean,
    ): PendingApproval? = decideByPerson(id, decidedBy, decidedByPersonId, approve)

    /**
     * One-time consumption: an EXECUTED approval can never be replayed. APPROVED -> EXECUTED is
     * one atomic step, so of N concurrent calls exactly one succeeds.
     *
     * @throws InvalidApprovalStateException if the approval is not currently APPROVED —
     *   e.g. a concurrent second consumption attempt on the same approval.
     */
    suspend fun markExecuted(id: String): PendingApproval?

    companion object {
        /** What a store holds unless it says otherwise; the Postgres stores' summary column width. */
        const val DEFAULT_MAX_SUMMARY_LENGTH = 1024
    }
}
