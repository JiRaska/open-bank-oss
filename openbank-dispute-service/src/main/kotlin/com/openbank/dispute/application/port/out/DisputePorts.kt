// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.port.out

import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeEvidence
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeTimelineEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.smallrye.mutiny.Uni
import java.time.LocalDate
import java.util.UUID

/** Outbound persistence port for the dispute aggregate. */
interface DisputeRepository {

    fun save(dispute: Dispute): Uni<Dispute>

    /**
     * Persist the dispute and [outbox] in the SAME transaction (transactional outbox,
     * ADR-0003/0050) — the open path's counterpart to [change].
     *
     * A dispute committed without its `dispute.opened` event is invisible to every consumer
     * downstream, and the one that matters is ADR-0220 D1's vulnerable-customer exclusion: a
     * customer with an open dispute must stop receiving promotional surfaces, and it can only know
     * that if opening one is announced.
     */
    fun save(dispute: Dispute, outbox: List<OutboxMessage>): Uni<Dispute>

    fun findById(id: UUID): Uni<Dispute?>

    fun findByReference(reference: String): Uni<Dispute?>

    fun findByAccountId(accountId: UUID): Uni<List<Dispute>>

    fun findByStatus(status: DisputeStatus): Uni<List<Dispute>>

    /**
     * Read, decide and write under one row lock, together with the timeline entry and events.
     * [change] returning null leaves the dispute as it is. The result is null for an unknown id.
     */
    fun change(id: UUID, change: (Dispute) -> DisputeChange?): Uni<Dispute?>
}

/** The legal deadline of every refund, wherever the refund is waiting. */
interface RefundDeadlineRepository {
    /** Refunds whose day is over and whose customer has no money back. */
    fun countOverdue(today: LocalDate): Uni<Long>

    /** Refunds that are late tomorrow unless somebody acts today. */
    fun countDueOn(today: LocalDate): Uni<Long>

    /**
     * Stores the refund of unauthorised disputes that have none: opened before refunds existed, or by
     * an older release during a rollout. Returns how many, at most [limit].
     */
    fun startMissing(limit: Int): Uni<Int>
}

data class DisputeChange(
    val dispute: Dispute,
    val timeline: DisputeTimelineEvent,
    val outbox: List<OutboxMessage> = emptyList(),
)

/** Outbound persistence port for dispute evidence artefacts. */
interface DisputeEvidenceRepository {

    fun save(evidence: DisputeEvidence): Uni<DisputeEvidence>

    fun findByDisputeId(disputeId: UUID): Uni<List<DisputeEvidence>>

    /** Evidence ordered oldest-first by chain [DisputeEvidence.sequence] — the shape [EvidenceChain] needs. */
    fun findByDisputeIdOrderedBySequence(disputeId: UUID): Uni<List<DisputeEvidence>>

    /** The current chain tail (highest [DisputeEvidence.sequence]) for a dispute, or null if none yet. */
    fun findLatestByDisputeId(disputeId: UUID): Uni<DisputeEvidence?>
}

/** Outbound persistence port for the dispute timeline (audit trail of lifecycle events). */
interface DisputeTimelineRepository {

    fun save(event: DisputeTimelineEvent): Uni<DisputeTimelineEvent>

    fun findByDisputeId(disputeId: UUID): Uni<List<DisputeTimelineEvent>>
}
