// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.usecase

import com.openbank.finrep.application.port.inbound.FinrepUseCase
import com.openbank.finrep.application.port.inbound.GetFinrepTemplateQuery
import com.openbank.finrep.application.port.inbound.ReconcileCommand
import com.openbank.finrep.application.port.inbound.RecordAcknowledgementCommand
import com.openbank.finrep.application.port.inbound.SubmissionHistoryPage
import com.openbank.finrep.application.port.inbound.SupervisorySubmissionUseCase
import com.openbank.finrep.application.port.inbound.XbrlCsvPreflightUseCase
import com.openbank.finrep.application.port.out.SupervisorySubmissionHistoryRepository
import com.openbank.finrep.application.port.out.SupervisorySubmissionRepository
import com.openbank.finrep.domain.model.FinrepTemplate
import com.openbank.finrep.domain.model.SubmissionAcknowledgement
import com.openbank.finrep.domain.model.SubmissionAttempt
import com.openbank.finrep.domain.model.SubmissionHistoryCursor
import com.openbank.finrep.domain.model.SubmissionHistoryFilter
import com.openbank.finrep.domain.model.SubmissionKey
import com.openbank.finrep.domain.model.SubmissionState
import com.openbank.finrep.domain.model.SupervisorySubmission
import com.openbank.finrep.domain.model.TransportOutcome
import com.openbank.finrep.domain.model.ValidationFailure
import com.openbank.finrep.domain.model.XbrlCsvPreflightState
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.ResourceNotFoundException
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Submission lifecycle for supervisory returns (ADR-0097 follow-up). Packaging is gated on the
 * XBRL-CSV preflight; the package is a MANIFEST (identity + framework/taxonomy versions, hashed),
 * not a rendered XBRL-CSV archive — no renderer exists yet, and this class never pretends one does.
 */
@ApplicationScoped
class SupervisorySubmissionService(
    private val repository: SupervisorySubmissionRepository,
    private val register: SupervisorySubmissionHistoryRepository,
    private val preflight: XbrlCsvPreflightUseCase,
    private val finrep: FinrepUseCase,
    private val clock: Clock,
    private val transmitter: SubmissionTransmitter,
) : SupervisorySubmissionUseCase {

    // A concurrent open of the same revision loses the unique-key race at INSERT; whatever the
    // persistence exception type, the row that won is the answer (200), never an unmapped 500.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun open(key: SubmissionKey, actor: String): Pair<SupervisorySubmission, Boolean> {
        repository.findByKey(key)?.let { return it to false }
        val draft = SupervisorySubmission(
            id = Ids.newId(),
            key = key,
            state = SubmissionState.DRAFT,
            createdBy = actor,
            createdAt = clock.instant(),
        )
        return try {
            repository.save(draft) to true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val winner = repository.findByKey(key) ?: throw e
            winner to false
        }
    }

    override suspend fun pkg(id: UUID, actor: String): SupervisorySubmission {
        val current = get(id)
        if (!current.packageable) return current
        // ONE render: the figures assessed are the figures frozen, never a second fetch that a
        // ledger correction in between could make differ from what passed preflight.
        val template = finrep.getTemplate(GetFinrepTemplateQuery(current.key.templateId, current.key.referencePeriod))
        val result = preflight.assess(template)
        if (result.state != XbrlCsvPreflightState.READY_FOR_RENDERING) {
            // Record the block FIRST, in its own committed transaction, and only then answer the
            // error: the write is complete before anything is thrown, so nothing can roll it back.
            val failures = result.blockers.map { ValidationFailure(it.code, it.reason) }
                .ifEmpty { listOf(ValidationFailure("PREFLIGHT_BLOCKED", "preflight state ${result.state}")) }
            if (!repository.transition(current, current.validationFailed(failures, actor, clock.instant()))) {
                throw changedConcurrently(current.id)
            }
            throw ResourceConflictException(
                "submission ${current.id} preflight BLOCKED: " + failures.joinToString { it.ruleId },
                code = "PREFLIGHT_BLOCKED",
            )
        }
        val content = packageDocument(
            current.key,
            result.reportingFrameworkVersion,
            result.dpmVersion,
            result.taxonomyVersion,
            canonicalCells(template),
        )
        val hash = sha256(content)
        val next = current.packaged(
            result.reportingFrameworkVersion,
            result.taxonomyVersion,
            hash,
            content,
            actor,
            clock.instant(),
        )
        if (!repository.transition(current, next)) throw changedConcurrently(current.id)
        return get(id)
    }

    override suspend fun approve(id: UUID, actor: String): SupervisorySubmission {
        val current = get(id)
        if (current.state == SubmissionState.APPROVED && current.approvedBy == actor) return current
        // The packager approving their own package throws SelfApprovalNotAllowedException → 403 (libs, ADR-0155).
        val next = current.approved(actor, clock.instant())
        if (!repository.transition(current, next)) {
            throw ResourceConflictException("submission $id changed while approving; re-read it", "CONFLICT")
        }
        return get(id)
    }

    override suspend fun submit(id: UUID, actor: String): SupervisorySubmission {
        val current = get(id)
        when (current.state) {
            SubmissionState.DRAFT, SubmissionState.VALIDATION_FAILED -> throw ResourceConflictException(
                "package the submission before submitting it",
                "NOT_PACKAGED",
            )

            SubmissionState.PACKAGED -> throw ResourceConflictException(
                "a second person must approve the package before it is submitted",
                "NOT_APPROVED",
            )

            SubmissionState.SUBMITTED, SubmissionState.ACKNOWLEDGED, SubmissionState.REJECTED -> return current

            SubmissionState.OUTCOME_UNKNOWN -> throw outcomeUnknown(id)

            SubmissionState.SUBMITTING -> {
                // A dead holder's claim must not wedge the return forever, nor be resubmitted:
                // the transport may have delivered, so a lapsed claim becomes OUTCOME_UNKNOWN.
                if (transmitter.claimExpired(current)) return transmitter.lapse(current, actor)
                throw inProgress(id)
            }

            SubmissionState.APPROVED -> Unit
        }
        // Claim BEFORE calling the transport: with a live adapter two concurrent calls would be a
        // double filing. Losing the claim means another caller is transmitting, or has finished.
        val claimedAt = clock.instant()
        val token = Ids.newId()
        if (!repository.claimForSubmission(current.id, claimedAt, token)) {
            val now = get(id)
            if (now.state in SETTLED) return now
            throw inProgress(id)
        }
        return transmitter.transmitClaimed(current.claimed(claimedAt, token), actor)
    }

    override suspend fun reconcile(id: UUID, command: ReconcileCommand, actor: String): SupervisorySubmission {
        if (command.sent) require(!command.reference.isNullOrBlank()) { "reference is required when sent = true" }
        var current = get(id)
        if (current.state == SubmissionState.SUBMITTING && transmitter.claimExpired(current)) {
            current = transmitter.lapse(current, actor)
        }
        if (current.state != SubmissionState.OUTCOME_UNKNOWN) {
            throw ResourceConflictException(
                "only an OUTCOME_UNKNOWN submission (or an expired claim) can be reconciled; state is ${current.state}",
                "NOT_RECONCILABLE",
            )
        }
        val now = clock.instant()
        val next = current.reconciled(command.sent, command.reference, now)
        val outcome = if (command.sent) TransportOutcome.SUBMITTED else TransportOutcome.FAILED
        val attempt = transmitter.attempt(
            current,
            "operator-reconcile",
            outcome,
            command.reference,
            command.note,
            actor,
            now,
        )
        val lapsedClaim = requireNotNull(current.claimId) { "an OUTCOME_UNKNOWN row always carries its claim id" }
        if (!repository.transition(
                SubmissionState.OUTCOME_UNKNOWN,
                next,
                attempt.copy(claimId = lapsedClaim),
                lapsedClaim,
            )
        ) {
            throw ResourceConflictException("submission $id changed while reconciling", "CONFLICT")
        }
        return get(id)
    }

    override suspend fun acknowledge(
        id: UUID,
        command: RecordAcknowledgementCommand,
        actor: String,
    ): SupervisorySubmission {
        require(command.reference.isNotBlank()) { "acknowledgement reference is required" }
        val current = get(id)
        val now = clock.instant()
        val ack = SubmissionAcknowledgement(command.accepted, command.reference, command.message, actor, now)
        // Domain check first (422 for a return that is not SUBMITTED), then a CONDITIONAL write: two
        // concurrent acknowledgements both read SUBMITTED, and only one may settle it — the loser
        // gets 409 instead of silently overwriting the winner's verdict.
        val next = current.acknowledged(ack)
        val attempt = transmitter.attempt(
            current,
            "supervisor-acknowledgement",
            if (command.accepted) TransportOutcome.SUBMITTED else TransportOutcome.REJECTED,
            command.reference,
            command.message,
            actor,
            now,
        ).copy(claimId = current.claimId)
        if (!repository.acknowledge(next, attempt)) {
            throw ResourceConflictException(
                "submission $id was acknowledged concurrently; re-read it before recording another acknowledgement",
                "CONFLICT",
            )
        }
        return get(id)
    }

    override suspend fun get(id: UUID): SupervisorySubmission =
        repository.findById(id) ?: throw ResourceNotFoundException("submission $id not found", "SUBMISSION_NOT_FOUND")

    override suspend fun list(templateId: String?): List<SupervisorySubmission> = repository.list(templateId)

    override suspend fun history(
        filter: SubmissionHistoryFilter,
        after: SubmissionHistoryCursor?,
        limit: Int,
    ): SubmissionHistoryPage {
        require(limit in 1..MAX_HISTORY_PAGE) { "limit must be between 1 and $MAX_HISTORY_PAGE (got $limit)" }
        val rows = register.history(filter, after, limit + 1)
        val page = rows.take(limit)
        val next = if (rows.size > limit) page.last().let { SubmissionHistoryCursor(it.createdAt, it.id) } else null
        return SubmissionHistoryPage(page, next)
    }

    override suspend fun attempts(id: UUID): List<SubmissionAttempt> {
        get(id)
        return repository.attempts(id)
    }

    internal companion object {
        private val SETTLED = setOf(SubmissionState.SUBMITTED, SubmissionState.ACKNOWLEDGED, SubmissionState.REJECTED)

        const val MAX_HISTORY_PAGE = 200

        /** One `row|col|currency=value` line per cell, sorted, scale-independent — what is filed. */
        fun canonicalCells(template: FinrepTemplate): String = template.cells
            .map { "${it.rowRef}|${it.colRef}|${it.currency}=${it.value.stripTrailingZeros().toPlainString()}" }
            .sorted()
            .joinToString("\n", postfix = "\n")

        /**
         * The frozen package: a manifest line, then the figures. Stored verbatim, hashed verbatim and
         * served verbatim, so `sha256(download) == packageHash` and attesting the hash attests the numbers.
         */
        fun packageDocument(
            key: SubmissionKey,
            framework: String,
            dpm: String,
            taxonomy: String,
            cells: String,
        ): String = listOf(
            key.templateId,
            key.referencePeriod.toString(),
            key.revision.toString(),
            framework,
            dpm,
            taxonomy,
        ).joinToString("|", prefix = "manifest=", postfix = "\n") + cells

        fun sha256(document: String): String = MessageDigest.getInstance("SHA-256")
            .digest(document.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

private fun outcomeUnknown(id: UUID) = ResourceConflictException(
    "submission $id may already have been delivered; an ADMIN must reconcile it before any resubmit",
    "OUTCOME_UNKNOWN",
)

private fun changedConcurrently(id: UUID) =
    ResourceConflictException("submission $id changed while packaging; re-read it", "CONFLICT")

private fun inProgress(id: UUID) =
    ResourceConflictException("submission $id is being transmitted by another request", "SUBMISSION_IN_PROGRESS")
