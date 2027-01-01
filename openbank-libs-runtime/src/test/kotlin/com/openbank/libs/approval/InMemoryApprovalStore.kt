// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval

import java.time.OffsetDateTime

/**
 * In-memory [ApprovalStore] test double, extracted from `AuthorizeInterceptorTest` (#3349).
 *
 * It re-implements the same rules as [com.openbank.libs.approval.impl.RedisApprovalStore] —
 * including the self-approval guard — which is exactly why it must not live as an anonymous copy
 * inside one test class. Two independent statements of a security rule drift: the copy is invisible
 * to any sweep over `src/main`, and if the production check is ever tightened (case-insensitive
 * comparison, subject-vs-name normalisation, a null-maker check) the double keeps certifying the old
 * behaviour.
 *
 * `ApprovalStoreContractTest` binds both implementations to one executable contract, which is the
 * only arrangement under which two copies of a rule are safe. Do not delete the guard below to
 * "remove the duplication": a double that permits what production forbids turns any future
 * interceptor test of a maker self-decide into a vacuous green, in the component the guard protects.
 *
 * [created] is load-bearing for the interceptor tests, and [createdAt] is fixed so `findPending`'s
 * ordering is deterministic.
 */
class InMemoryApprovalStore(
    private val namespace: String = "test",
    private val backing: MutableMap<String, PendingApproval> = mutableMapOf(),
    private val maxPendingPerMakerAction: Int = 20,
) : ApprovalStore {
    val created = mutableListOf<PendingApproval>()
    private var nextId = 0

    // Every operation is one critical section, so the store is atomic the way the Redis Lua
    // scripts are — the contract's concurrency cases hold it to that.
    private val lock = Any()

    private fun key(id: String) = "$namespace:$id"

    override val maxSummaryLength: Int = ApprovalRequestBinding.MAX_SUMMARY_LENGTH

    override suspend fun create(
        action: String,
        resourceId: String?,
        makerId: String,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval = createByPerson(action, resourceId, makerId, null, ttlSeconds, binding, makerActorKind)

    override suspend fun createByPerson(
        action: String,
        resourceId: String?,
        makerId: String,
        makerPersonId: String?,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval = synchronized(lock) {
        val open = backing.filterKeys { it.startsWith("$namespace:") }.values
            .count { it.status == ApprovalStatus.PENDING && it.action == action && it.makerId == makerId }
        if (open >= maxPendingPerMakerAction) throw ApprovalLimitExceededException(action, maxPendingPerMakerAction)
        val approval = PendingApproval(
            id = "approval-${nextId++}",
            action = action,
            resourceId = resourceId,
            makerId = makerId,
            status = ApprovalStatus.PENDING,
            createdAt = OffsetDateTime.parse("2026-06-22T10:20:00Z"),
            requestFingerprint = binding?.fingerprint,
            summary = binding?.summary,
            makerActorKind = makerActorKind,
            makerPersonId = makerPersonId,
        )
        created += approval
        backing[key(approval.id)] = approval
        approval
    }

    override suspend fun find(id: String): PendingApproval? = synchronized(lock) { backing[key(id)] }

    override suspend fun findPending(limit: Int): List<PendingApproval> = synchronized(lock) {
        backing.filterKeys { it.startsWith("$namespace:") }.values
            .filter { it.status == ApprovalStatus.PENDING }.sortedBy { it.createdAt }.take(limit)
    }

    override suspend fun decide(id: String, decidedBy: String, approve: Boolean): PendingApproval? =
        decideByPerson(id, decidedBy, null, approve)

    override suspend fun decideByPerson(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        approve: Boolean,
    ): PendingApproval? = decideByPersonInRoles(id, decidedBy, decidedByPersonId, emptySet(), approve)

    override suspend fun decideByPersonInRoles(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        decidedByRoles: Set<String>,
        approve: Boolean,
    ): PendingApproval? = synchronized(lock) {
        val approval = backing[key(id)] ?: return null
        // Segregation of duties, checked BEFORE the status guard — same order as RedisApprovalStore,
        // and the contract test asserts that order rather than assuming it.
        if (decidedBy == approval.makerId) throw SelfApprovalNotAllowedException(approval.makerId)
        if (decidedByPersonId != null && decidedByPersonId == approval.makerPersonId) {
            throw SelfApprovalNotAllowedException(approval.makerId)
        }
        if (approval.status != ApprovalStatus.PENDING) {
            throw InvalidApprovalStateException(id, ApprovalStatus.PENDING, approval.status)
        }
        val decided = approval.copy(
            status = if (approve) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED,
            decidedBy = decidedBy,
            decidedByPersonId = decidedByPersonId,
            decidedByRoles = decidedByRoles,
        )
        backing[key(id)] = decided
        decided
    }

    override suspend fun markExecuted(id: String): PendingApproval? = synchronized(lock) {
        val approval = backing[key(id)] ?: return null
        if (approval.status != ApprovalStatus.APPROVED) {
            throw InvalidApprovalStateException(id, ApprovalStatus.APPROVED, approval.status)
        }
        val executed = approval.copy(status = ApprovalStatus.EXECUTED)
        backing[key(id)] = executed
        executed
    }
}
