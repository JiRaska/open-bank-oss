// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Clock
import java.util.UUID

/** An opaque, service-owned comparison token plus the two statuses shown on the human surface. */
data class LifecycleState(val revision: String, val status: String, val target: String)

data class LifecycleDraft(val reason: String, val revision: String)
data class LifecycleDecision(val approve: Boolean?, val fingerprint: String)
enum class LifecycleOutcome { PENDING, REJECTED, EXECUTED }

data class LifecycleReceipt(val approvalId: String, val status: LifecycleOutcome)
data class LifecycleInboxEntry(val approvalId: String, val resourceId: String, val action: String)

data class LifecycleReview(
    val approvalId: String,
    val action: String,
    val resourceId: UUID,
    val makerId: String,
    val fingerprint: String,
    val state: LifecycleState,
    val reason: String,
)

/**
 * Mandatory operator branch for ADR-0224 D3, independent of the interceptor's advisory mode.
 * Only the resource selects the action and use case. The checker can answer yes/no to a digest
 * but cannot supply another command. The service must still compare the revision on the write.
 */
class OperatorLifecycle(
    private val store: ApprovalStore,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val identity: SecurityIdentity,
) {
    private data class Actor(val subject: UUID, val person: String)

    private fun staff(): Actor {
        val token = identity.principal as? JsonWebToken ?: forbidden()
        if (!ServiceAccountIdentity.isInteractiveHumanToken(token)) forbidden()
        if (identity.roles.any { it in MACHINE_OR_DEMO }) forbidden()
        val account = runCatching { UUID.fromString(token.subject) }.getOrNull() ?: forbidden()
        val evidence = StaffIdentities.from(token)
        val time = token.getClaim<Any?>("auth_time")?.toString()?.toLongOrNull() ?: forbidden()
        val now = clock.instant().epochSecond
        if (!evidence.strongAuth || token.getClaim<Any?>("acr") != "passkey-stepup") forbidden()
        if (time !in (now - MAX_SESSION_AGE)..now) forbidden()
        return Actor(account, evidence.person ?: forbidden())
    }

    suspend fun inspect(current: suspend () -> LifecycleState): LifecycleState {
        staff()
        return current()
    }

    suspend fun pending(actions: Set<String>): List<LifecycleInboxEntry> {
        val viewer = staff()
        return store.findPending().mapNotNull { item ->
            val resourceId = item.resourceId ?: return@mapNotNull null
            val person = item.makerPersonId ?: return@mapNotNull null
            if (
                item.action !in actions ||
                item.makerId == viewer.subject.toString() ||
                person.equals(viewer.person, ignoreCase = true)
            ) {
                return@mapNotNull null
            }
            LifecycleInboxEntry(item.id, resourceId, item.action)
        }
    }

    suspend fun propose(
        action: String,
        target: UUID,
        draft: LifecycleDraft,
        current: suspend () -> LifecycleState,
    ): LifecycleReceipt {
        val maker = staff()
        if (!validReason(draft.reason)) throw BadRequestException()
        val state = current()
        if (state.revision != draft.revision) conflict()
        val request = Request(action, target, maker.subject, state, draft.reason, UUID.randomUUID())
        val binding = request.binding(maker.person)
        val pending = store.createByPerson(
            action = action,
            resourceId = target.toString(),
            makerId = maker.subject.toString(),
            makerPersonId = maker.person,
            ttlSeconds = TTL,
            binding = binding,
            makerActorKind = MakerActorKind.HUMAN,
        )
        if (pending.status != ApprovalStatus.PENDING || pending.makerPersonId != maker.person) conflict()
        if (pending.requestFingerprint != binding.fingerprint || pending.summary != binding.summary) {
            conflict()
        }
        return LifecycleReceipt(pending.id, LifecycleOutcome.PENDING)
    }

    suspend fun review(action: String, target: UUID, approvalId: String): LifecycleReview {
        val checker = staff()
        val item = store.find(approvalId) ?: throw NotFoundException()
        if (item.id != approvalId || item.decidedBy != null) conflict()
        val maker = item.makerPersonId?.takeIf { it.isNotBlank() } ?: conflict()
        if (item.makerId == checker.subject.toString() || maker.equals(checker.person, ignoreCase = true)) {
            throw ForbiddenException()
        }
        if (
            item.status != ApprovalStatus.PENDING ||
            item.makerActorKind != MakerActorKind.HUMAN ||
            item.createdAt.plusSeconds(TTL).toInstant() <= clock.instant()
        ) {
            conflict()
        }
        return verifiedRequest(item, action, target, maker)
    }

    // The summary is only a way to reconstruct a display. Rebuild the canonical request and
    // verify it against the immutable fingerprint, including service, action, target and both maker IDs.
    private fun verifiedRequest(item: PendingApproval, action: String, target: UUID, person: String): LifecycleReview {
        if (item.action != action || item.resourceId != target.toString()) conflict()
        val request = runCatching {
            mapper.readValue(item.summary ?: "", Request::class.java)
        }.getOrNull() ?: conflict()
        if (request.action != action || request.target != target) conflict()
        if (request.maker.toString() != item.makerId || !validReason(request.reason)) conflict()
        val fingerprint = request.binding(person).fingerprint
        if (fingerprint != item.requestFingerprint) conflict()
        return LifecycleReview(item.id, action, target, item.makerId, fingerprint, request.state, request.reason)
    }

    suspend fun decide(
        reviewed: LifecycleReview,
        decision: LifecycleDecision,
        current: suspend () -> LifecycleState,
        apply: suspend (UUID) -> Unit,
    ): LifecycleReceipt {
        val actor = staff()
        val approve = decision.approve ?: throw BadRequestException()
        val id = reviewed.approvalId
        val latest = review(reviewed.action, reviewed.resourceId, id)
        if (latest != reviewed || latest.fingerprint != decision.fingerprint) conflict()
        if (approve && current() != latest.state) conflict()
        val checker = actor.subject.toString()
        val voted = guarded {
            store.decideByPerson(id, checker, actor.person, approve)
        }
        val verdict = if (approve) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED
        validateReceipt(voted, latest, checker, verdict)
        if (!approve) return LifecycleReceipt(id, LifecycleOutcome.REJECTED)
        // Redis and the aggregate DB are distinct stores. Claim once before dispatch. A failed
        // or ambiguous command is never replayed. Only a successful use case yields EXECUTED here.
        val claimed = guarded { store.markExecuted(id) }
        validateReceipt(claimed, latest, checker, ApprovalStatus.EXECUTED)
        apply(actor.subject)
        return LifecycleReceipt(id, LifecycleOutcome.EXECUTED)
    }

    private fun validateReceipt(
        row: PendingApproval,
        latest: LifecycleReview,
        checker: String,
        status: ApprovalStatus,
    ) {
        if (row.id != latest.approvalId || row.status != status || row.decidedBy != checker) conflict()
        if (row.requestFingerprint != latest.fingerprint) conflict()
    }

    private suspend fun guarded(step: suspend () -> PendingApproval?): PendingApproval = try {
        step() ?: conflict()
    } catch (_: InvalidApprovalStateException) {
        conflict()
    }

    private fun Request.binding(person: String): ApprovalRequestBinding {
        val json = mapper.writeValueAsString(this)
        val fingerprint = AuditChain.sha256Hex(mapper.writeValueAsString(listOf(person, json)))
        return ApprovalRequestBinding(fingerprint, json)
    }

    private data class Request(
        val action: String,
        val target: UUID,
        val maker: UUID,
        val state: LifecycleState,
        val reason: String,
        val nonce: UUID,
    )

    companion object {
        private val MACHINE_OR_DEMO = setOf("ROLE_API", "ROLE_DEMO")
        private const val TTL = 900L
        private const val MAX_SESSION_AGE = 300L
        private const val REASON_LIMIT = 240

        private fun forbidden(): Nothing = throw ForbiddenException()

        private fun validReason(reason: String): Boolean {
            if (reason.isBlank() || reason.length > REASON_LIMIT) return false
            return reason == reason.trim() && reason.none(Char::isISOControl)
        }

        fun conflict(): Nothing = throw ClientErrorException("Stale or consumed proposal", Response.Status.CONFLICT)
    }
}
