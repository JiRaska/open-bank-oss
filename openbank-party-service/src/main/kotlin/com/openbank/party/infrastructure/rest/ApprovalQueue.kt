// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval

/**
 * The part of the service's approvals that one endpoint may list and decide; the rest is unknown to it.
 *
 * Every member of [ApprovalStore] is written out and nothing is delegated with `by`: a delegated member
 * would reach the approvals of the other queue. `ApprovalQueueTest` fails when the port gains a member
 * that is missing here. A queue creates nothing.
 *
 * With [deciderRoles] every decision by a person also records those roles; the supplier is read at the decision.
 */
internal class ApprovalQueue(
    private val store: ApprovalStore,
    private val deciderRoles: (() -> Set<String>)? = null,
    private val covers: (PendingApproval) -> Boolean,
) : ApprovalStore {

    override val maxSummaryLength: Int
        get() = store.maxSummaryLength

    override suspend fun create(
        action: String,
        resourceId: String?,
        makerId: String,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval = createsNothing()

    override suspend fun createByPerson(
        action: String,
        resourceId: String?,
        makerId: String,
        makerPersonId: String?,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval = createsNothing()

    override suspend fun find(id: String): PendingApproval? = store.find(id)?.takeIf(covers)

    /**
     * The store counts [limit] over both queues, so the page is widened until this queue has its
     * share or the store has nothing more to give. What can be open at once is bounded by the
     * store's cap per requester and action.
     */
    override suspend fun findPending(limit: Int): List<PendingApproval> {
        var asked = limit
        var page = store.findPending(asked)
        var own = page.filter(covers)
        while (own.size < page.size && own.size < limit) {
            asked *= 2
            val wider = store.findPending(asked)
            if (wider.size <= page.size) break
            page = wider
            own = page.filter(covers)
        }
        return own.take(limit)
    }

    override suspend fun decide(id: String, decidedBy: String, approve: Boolean): PendingApproval? =
        find(id)?.let { store.decide(id, decidedBy, approve) }

    override suspend fun decideByPerson(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        approve: Boolean,
    ): PendingApproval? = find(id)?.let {
        if (deciderRoles == null) {
            store.decideByPerson(id, decidedBy, decidedByPersonId, approve)
        } else {
            store.decideByPersonInRoles(id, decidedBy, decidedByPersonId, deciderRoles.invoke(), approve)
        }
    }

    override suspend fun decideByPersonInRoles(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        decidedByRoles: Set<String>,
        approve: Boolean,
    ): PendingApproval? =
        find(id)?.let { store.decideByPersonInRoles(id, decidedBy, decidedByPersonId, decidedByRoles, approve) }

    override suspend fun markExecuted(id: String): PendingApproval? = find(id)?.let { store.markExecuted(id) }

    private fun createsNothing(): Nothing = throw UnsupportedOperationException("an approval queue creates nothing")
}
