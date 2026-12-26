// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.application.usecase

import com.openbank.dispute.application.port.`in`.GetDisputeUseCase
import com.openbank.dispute.application.port.`in`.OpenDisputeUseCase
import com.openbank.dispute.application.port.`in`.UpdateDisputeUseCase
import com.openbank.dispute.application.port.out.DisputeChange
import com.openbank.dispute.application.port.out.DisputeEvidenceRepository
import com.openbank.dispute.application.port.out.DisputeRepository
import com.openbank.dispute.application.port.out.DisputeTimelineRepository
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.DisputeEvidence
import com.openbank.dispute.domain.model.DisputeRefund
import com.openbank.dispute.domain.model.DisputeResolution
import com.openbank.dispute.domain.model.DisputeStatus
import com.openbank.dispute.domain.model.DisputeTimelineEvent
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.EvidenceChain
import com.openbank.dispute.domain.model.EvidenceChainVerification
import com.openbank.dispute.domain.model.OpenDisputeRequest
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.domain.model.RemediationOutcome
import com.openbank.dispute.domain.model.ResolveDisputeRequest
import com.openbank.dispute.domain.model.UpdateDisputeRequest
import com.openbank.dispute.domain.model.requireDisputeAmount
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

@ApplicationScoped
class DisputeService(
    private val disputeRepo: DisputeRepository,
    private val evidenceRepo: DisputeEvidenceRepository,
    private val timelineRepo: DisputeTimelineRepository,
    @ConfigProperty(name = "openbank.dispute.resolution-sla-days", defaultValue = "45")
    private val resolutionSlaDays: Long,
    @ConfigProperty(name = "openbank.dispute.chargeback-window-days", defaultValue = "120")
    private val chargebackWindowDays: Long,
    private val clock: Clock,
) : OpenDisputeUseCase,
    UpdateDisputeUseCase,
    GetDisputeUseCase {

    // CDI constructor (Clock is not a CDI bean): bank time is Europe/Prague, like ComplaintService.
    @Inject
    constructor(
        disputeRepo: DisputeRepository,
        evidenceRepo: DisputeEvidenceRepository,
        timelineRepo: DisputeTimelineRepository,
        @ConfigProperty(name = "openbank.dispute.resolution-sla-days", defaultValue = "45")
        resolutionSlaDays: Long,
        @ConfigProperty(name = "openbank.dispute.chargeback-window-days", defaultValue = "120")
        chargebackWindowDays: Long,
    ) : this(disputeRepo, evidenceRepo, timelineRepo, resolutionSlaDays, chargebackWindowDays, Clock.system(BANK_TIME))

    override fun open(request: OpenDisputeRequest): Uni<Dispute> {
        requireDisputeAmount("amount", request.amount)
        val reference = "DSP-${System.currentTimeMillis()}"
        val now = OffsetDateTime.now(clock)
        val dispute = Dispute(
            reference = reference,
            transactionId = request.transactionId,
            accountId = request.accountId,
            partyId = request.partyId,
            disputeType = request.disputeType,
            amount = request.amount,
            currency = request.currency,
            description = request.description,
            merchantName = request.merchantName,
            merchantId = request.merchantId,
            transactionDate = request.transactionDate,
            filingDate = LocalDate.now(clock),
            resolutionDeadline = LocalDate.now(clock).plusDays(resolutionSlaDays),
            refund = if (request.disputeType == DisputeType.UNAUTHORIZED) {
                DisputeRefund.reportedOn(LocalDate.now(clock))
            } else {
                null
            },
            createdAt = now,
            updatedAt = now,
        )
        // The timeline row and the Kafka event are NOT the same thing, and the difference was a
        // real gap: "OPENED" below is a DisputeTimelineEvent — an audit entry inside this service
        // — so until now nothing outside dispute-service could learn that a customer had opened
        // one. ADR-0220 D1 needs exactly that fact to stop sending promotional surfaces to a
        // customer in dispute, and #4070 records that the absence made the exclusion unbuildable.
        return disputeRepo.save(dispute, listOf(openedOutboxMessage(dispute))).flatMap { saved ->
            val event = DisputeTimelineEvent(
                disputeId = saved.id,
                eventType = "OPENED",
                description = "Dispute opened: ${request.disputeType.name}",
                actor = "CUSTOMER",
                createdAt = OffsetDateTime.now(clock),
            )
            timelineRepo.save(event).map { saved }
        }
    }

    override fun update(id: UUID, request: UpdateDisputeRequest): Uni<Dispute> {
        request.chargebackAmount?.let { requireDisputeAmount("chargebackAmount", it) }
        return change(id) { dispute -> updated(dispute, request, request.resolvedBy ?: "SYSTEM") }
    }

    private fun updated(dispute: Dispute, request: UpdateDisputeRequest, actor: String): DisputeChange {
        val now = OffsetDateTime.now(clock)
        val status = request.status
        val moves = status != null && status != dispute.status
        val updated = dispute.copy(
            status = status ?: dispute.status,
            resolution = request.resolution ?: dispute.resolution,
            chargebackAmount = request.chargebackAmount ?: dispute.chargebackAmount,
            resolvedBy = request.resolvedBy ?: dispute.resolvedBy,
            resolvedAt = if (status in TERMINAL_STATUSES) now else dispute.resolvedAt,
            refund = if (status != null && moves) dispute.refund?.onStatus(status) else dispute.refund,
            updatedAt = now,
        )
        // #8745 finding 2: this endpoint knowingly handles the three terminal statuses
        // (it stamps resolvedAt for them), so the same terminal state emitted
        // dispute.resolved through resolveRemediation and NOTHING through here — an
        // ADR-0220 exclusion applied on dispute.opened would never lift for a dispute
        // resolved on this path. Mirror doResolve: the transition INTO a terminal
        // status carries the event, committed atomically with the row.
        val ends = updated.status in TERMINAL_STATUSES && dispute.status !in TERMINAL_STATUSES
        return DisputeChange(
            dispute = updated,
            timeline = timeline(updated, "STATUS_CHANGED", "Status updated to ${updated.status.name}", actor),
            outbox = if (ends) listOf(resolvedOutboxMessage(updated)) else emptyList(),
        )
    }

    /** Decides on the locked row, so two concurrent decisions about one dispute cannot both apply. */
    private fun change(id: UUID, change: (Dispute) -> DisputeChange): Uni<Dispute> = disputeRepo.change(id, change)
        .onItem().ifNull().failWith { IllegalArgumentException("Dispute not found: $id") }
        .map { checkNotNull(it) }

    private fun timeline(dispute: Dispute, type: String, description: String, actor: String) = DisputeTimelineEvent(
        disputeId = dispute.id,
        eventType = type,
        description = description,
        actor = actor.take(MAX_ACTOR),
        createdAt = OffsetDateTime.now(clock),
    )

    /**
     * Append an evidence item to the dispute's tamper-evident chain (ADR-0117 hardening §1/§2).
     * Reads the chain tail (highest [DisputeEvidence.sequence] so far), stamps the new item with
     * the next sequence + prevHash via [EvidenceChain.append], and persists it. Concurrency note:
     * two concurrent `addEvidence` calls for the SAME dispute racing on the same tail read could
     * both compute the same next sequence — the unique `(dispute_id, sequence)` index added in
     * V6 turns that race into a persist-time constraint violation rather than a silently corrupted
     * chain, matching the "detect, don't silently accept" spirit of ADR-0133. Serializing writes
     * per-dispute (mutex/advisory lock, as audit-service does globally) is a follow-up if this
     * proves to matter at this service's evidence-submission volume.
     */
    override fun addEvidence(disputeId: UUID, evidence: DisputeEvidence): Uni<DisputeEvidence> =
        evidenceRepo.findLatestByDisputeId(disputeId).flatMap { previous ->
            val stamped = evidence.copy(disputeId = disputeId, submittedAt = OffsetDateTime.now(clock))
            val chained = EvidenceChain.append(stamped, previous)
            evidenceRepo.save(chained).flatMap { saved ->
                val event = DisputeTimelineEvent(
                    disputeId = disputeId,
                    eventType = "EVIDENCE_ADDED",
                    description = "Evidence added: ${evidence.evidenceType}",
                    actor = evidence.submittedBy,
                    createdAt = OffsetDateTime.now(clock),
                )
                timelineRepo.save(event).map { saved }
            }
        }

    override fun withdraw(id: UUID, actor: String): Uni<Dispute> = change(id) { dispute ->
        check(dispute.status !in DECIDED) { "Dispute $id is already ${dispute.status} and cannot be withdrawn" }
        val request = UpdateDisputeRequest(
            status = DisputeStatus.WITHDRAWN,
            resolution = DisputeResolution.WITHDRAWN,
            resolvedBy = actor.take(MAX_ACTOR),
        )
        updated(dispute, request, actor)
    }

    override fun escalate(id: UUID, actor: String): Uni<Dispute> = change(id) { dispute ->
        updated(dispute, UpdateDisputeRequest(DisputeStatus.ESCALATED, resolvedBy = actor.take(MAX_ACTOR)), actor)
    }

    /**
     * Record the remediation verdict (ADR-0117 hardening §3). Only reachable from an
     * evidence-gathering state ([RESOLVABLE_FROM]); a case already terminal (resolved, withdrawn,
     * escalated) cannot be re-resolved through this path. [RemediationOutcome.PARTIAL] requires a
     * [ResolveDisputeRequest.remediationAmount] strictly between zero and the dispute's claimed
     * amount.
     *
     * On [RemediationOutcome.UPHELD] or [RemediationOutcome.PARTIAL], emits a
     * `dispute.remediation_requested` event alongside `dispute.resolved` in the SAME transaction
     * (transactional outbox) describing the compensating action a downstream consumer may take.
     * This service's job per ADR-0117 is to emit it, not to call a ledger/billing reversal itself.
     *
     * For [DisputeType.UNAUTHORIZED] the event is what makes transaction-service pay (#15759), so
     * it is not emitted here: the refund waits for a second person, see [DisputeRefundService].
     */
    override fun resolve(id: UUID, request: ResolveDisputeRequest, decidedBy: String): Uni<Dispute> {
        if (request.outcome == RemediationOutcome.PARTIAL) {
            request.remediationAmount?.let { requireDisputeAmount("remediationAmount", it) }
        }
        return change(id) { dispute ->
            check(dispute.status in RESOLVABLE_FROM) {
                "Dispute $id cannot be resolved from status ${dispute.status}; must be one of $RESOLVABLE_FROM"
            }
            require(
                request.outcome != RemediationOutcome.PARTIAL ||
                    isValidPartialAmount(request.remediationAmount, dispute.amount),
            ) { "PARTIAL remediation requires remediationAmount in (0, ${dispute.amount})" }
            resolved(dispute, request, decidedBy)
        }
    }

    private fun resolved(dispute: Dispute, request: ResolveDisputeRequest, decidedBy: String): DisputeChange {
        val now = OffsetDateTime.now(clock)
        val remediationAmount = when (request.outcome) {
            RemediationOutcome.UPHELD -> dispute.amount
            RemediationOutcome.PARTIAL -> request.remediationAmount
            RemediationOutcome.REJECTED -> null
        }
        val resolvedStatus = if (request.outcome == RemediationOutcome.REJECTED) {
            DisputeStatus.RESOLVED_MERCHANT
        } else {
            DisputeStatus.RESOLVED_CUSTOMER
        }
        val updated = dispute.copy(
            status = resolvedStatus,
            remediationOutcome = request.outcome,
            remediationAmount = remediationAmount,
            resolvedAt = now,
            resolvedBy = request.resolvedBy,
            refund = dispute.refund?.let {
                if (request.outcome == RemediationOutcome.REJECTED) {
                    it.onStatus(resolvedStatus)
                } else {
                    check(it.status == RefundStatus.UNDECIDED) { "The refund of dispute ${dispute.id} is ${it.status}" }
                    it.accepted(decidedBy)
                }
            },
            updatedAt = now,
        )
        val messages = buildList {
            add(resolvedOutboxMessage(updated))
            if (request.outcome != RemediationOutcome.REJECTED && updated.refund == null) {
                add(remediationRequestedOutboxMessage(updated, clock))
            }
        }
        val description = "Resolved: ${request.outcome.name}" + (request.notes?.let { " — $it" } ?: "")
        return DisputeChange(updated, timeline(updated, "RESOLVED", description, request.resolvedBy), messages)
    }

    private fun isValidPartialAmount(amount: BigDecimal?, claimAmount: BigDecimal): Boolean =
        amount != null && amount > BigDecimal.ZERO && amount < claimAmount

    /**
     * The `dispute.opened` event.
     *
     * `partyId` is the field that makes this consumable at all — a consumer holding only a
     * disputeId would have to call back into this service to learn whose dispute it is, on a path
     * where that lookup is exactly what the ADR-0220 eligibility snapshot exists to avoid. Paired
     * with the existing `dispute.resolved`, the two bracket the window during which a customer is
     * in dispute, so a consumer can both apply and lift the exclusion.
     *
     * `occurredAt` is the OPENING instant — `dispute.createdAt`, the same value `openedAt` already
     * carries — converted with `.toInstant()` (#8352). Two separate points, and the second is the
     * one a rename alone would have missed:
     *  - `openedAt` is not a spelling `AuditConsumer.eventTime` accepts. It reads `occurredAt` and
     *    only `occurredAt`, so every `dispute.opened` row in the ten-year audit trail recorded the
     *    consumer's ingest clock as the moment a customer disputed a payment.
     *  - `createdAt` is an `OffsetDateTime`, and this file's two sibling builders both spell
     *    `.toInstant()` for that reason. `openedAt` is left exactly as it was — additive, no
     *    existing field changes name, place or form.
     *
     * Why this one builder was missed by the #3914/#3926 sweep that patched its two siblings:
     * `dispute.opened` was introduced by #4087, which merged about three hours BEFORE that sweep
     * did — so the sweep's branch, cut earlier, could not see the sibling it was about to acquire.
     */
    private fun openedOutboxMessage(dispute: Dispute): OutboxMessage = OutboxMessage(
        aggregateId = dispute.id,
        eventType = "dispute.opened",
        payload = """{"eventType":"dispute.opened","disputeId":"${dispute.id}",""" +
            """"reference":"${dispute.reference}","partyId":"${dispute.partyId}",""" +
            """"disputeType":"${dispute.disputeType}","status":"${dispute.status}",""" +
            """"openedAt":"${dispute.createdAt}",""" +
            """"occurredAt":"${dispute.createdAt.toInstant()}",""" +
            """"sourceService":"$SOURCE_SERVICE"}""",
        createdAt = Instant.now(clock),
    )

    /**
     * `occurredAt` is the RESOLUTION instant, not the outbox-write instant (#3914).
     *
     * The two are within microseconds of each other here — both come from the same injected clock
     * inside one transaction — so the choice looks cosmetic and is not: the outbox row's own
     * `createdAt` already records when the row was written, and duplicating it under the name of
     * the business time would make the audit trail assert something it did not measure. The
     * resolution is the event; `dispute.resolvedAt` is when it happened.
     */
    private fun resolvedOutboxMessage(dispute: Dispute): OutboxMessage = OutboxMessage(
        aggregateId = dispute.id,
        eventType = "dispute.resolved",
        // partyId added alongside dispute.opened: without it a consumer can learn that a customer
        // entered dispute but never that they left it, so an ADR-0220 exclusion applied on open
        // would never lift. Additive, and `dispute.remediation_requested` already carries one.
        payload = """{"eventType":"dispute.resolved","disputeId":"${dispute.id}",""" +
            """"reference":"${dispute.reference}","partyId":"${dispute.partyId}",""" +
            // WITHDRAWN reaches this builder with no remediation outcome (`update` does not set
            // one, and the domain default is null), so interpolating it inside quotes puts the
            // four-character string "null" in the field. Only THIS builder can see a null:
            // `remediationRequestedOutboxMessage` is reached solely from doResolve, where
            // `remediationOutcome = request.outcome` is non-null by type.
            """"outcome":${dispute.remediationOutcome?.let { "\"$it\"" } ?: "null"},""" +
            """"status":"${dispute.status}","resolvedAt":"${dispute.resolvedAt}",""" +
            """"occurredAt":"${dispute.resolvedAt?.toInstant() ?: Instant.now(clock)}",""" +
            """"sourceService":"$SOURCE_SERVICE"}""",
        createdAt = Instant.now(clock),
    )

    override fun getDispute(id: UUID): Uni<Dispute?> = disputeRepo.findById(id)
    override fun getByReference(reference: String): Uni<Dispute?> = disputeRepo.findByReference(reference)
    override fun listByAccount(accountId: UUID): Uni<List<Dispute>> = disputeRepo.findByAccountId(accountId)
    override fun listByStatus(status: DisputeStatus): Uni<List<Dispute>> = disputeRepo.findByStatus(status)
    override fun getTimeline(disputeId: UUID): Uni<List<DisputeTimelineEvent>> = timelineRepo.findByDisputeId(disputeId)
    override fun getEvidence(disputeId: UUID): Uni<List<DisputeEvidence>> = evidenceRepo.findByDisputeId(disputeId)

    override fun verifyEvidenceChain(disputeId: UUID): Uni<EvidenceChainVerification> =
        evidenceRepo.findByDisputeIdOrderedBySequence(disputeId).map { items ->
            EvidenceChain.verify(disputeId, items)
        }

    companion object {
        private val BANK_TIME: ZoneId = ZoneId.of("Europe/Prague")

        /**
         * The states in which a dispute is over. Declared once because [update] needs it twice --
         * for the `resolvedAt` stamp and for the `dispute.resolved` emission -- and the two
         * disagreeing about what "terminal" means is precisely how a terminal transition once
         * stamped a resolution time while announcing nothing (#8745 finding 2).
         */
        internal val TERMINAL_STATUSES = setOf(
            DisputeStatus.RESOLVED_CUSTOMER,
            DisputeStatus.RESOLVED_MERCHANT,
            DisputeStatus.WITHDRAWN,
        )

        private val DECIDED = setOf(DisputeStatus.RESOLVED_CUSTOMER, DisputeStatus.RESOLVED_MERCHANT)

        /** Length of `disputes.resolved_by` and `dispute_timeline.actor`. */
        private const val MAX_ACTOR = 64

        /** States from which a remediation resolution may be recorded (evidence-gathering states). */
        internal val RESOLVABLE_FROM = setOf(
            DisputeStatus.OPEN,
            DisputeStatus.UNDER_REVIEW,
            DisputeStatus.PENDING_CUSTOMER,
            DisputeStatus.PENDING_MERCHANT,
        )

        /**
         * Producing service, read by `AuditConsumer.resolveSourceService` as the strongest
         * (EVENT-sourced) attribution — issue #3994/#5256. Before this field, `TopicAttribution`
         * already resolves `openbank.dispute.events` -> `dispute-service` correctly, but only as
         * TOPIC-sourced — and audit-service DOES subscribe to this topic today (it is in
         * `application.yaml`'s consumed-topics list), so this is a live attribution improvement.
         * Value matches the fleet's audit convention: the module directory without the
         * `openbank-` prefix, the same spelling `TopicAttribution` already maps this topic to.
         */
        internal const val SOURCE_SERVICE = "dispute-service"
    }
}
