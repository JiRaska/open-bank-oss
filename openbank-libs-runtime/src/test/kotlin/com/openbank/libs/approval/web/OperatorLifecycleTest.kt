// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.InMemoryApprovalStore
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRecord
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.ReserveResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.Principal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class OperatorLifecycleTest {
    private val store = InMemoryApprovalStore()
    private val mapper = jacksonObjectMapper()
    private val now = Instant.parse("2026-06-22T10:20:00Z")
    private val target = UUID.randomUUID()
    private val revision = LifecycleState("9", "ACTIVE", "FROZEN")
    private val draft = LifecycleDraft("CASE-123", revision.revision)
    private val makerId = UUID.randomUUID()
    private val checkerId = UUID.randomUUID()
    private val action = "operator.account.freeze"

    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val keys = mockk<IdempotencyStore>()
    private val replay = IndependentProposalGuard(mapper, keys, "account-lifecycle", clock)

    private fun staff(subjectId: UUID, person: String?, authAge: Long = 0L) =
        OperatorLifecycle(store, mapper, clock, identity(subjectId, person, authAge))

    private fun identity(subjectId: UUID, person: String?, authAge: Long = 0L): SecurityIdentity {
        val token = mockk<JsonWebToken>()
        every { token.name } returns "operator"
        every { token.subject } returns subjectId.toString()
        val claims = mapOf(
            "azp" to "openbank-admin-ui",
            "preferred_username" to "operator",
            "sub" to subjectId.toString(),
            "auth_time" to now.epochSecond - authAge,
            "acr" to "passkey-stepup",
            "amr" to listOf("webauthn"),
            "person_id" to person,
        )
        every<Any?> { token.getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
        val human = mockk<SecurityIdentity>()
        every<Principal> { human.principal } returns token
        every { human.roles } returns setOf("ROLE_ADMIN")
        return human
    }

    private val maker by lazy { staff(makerId, "person-a") }
    private val checker by lazy { staff(checkerId, "person-b") }

    @Test
    fun `a vote alone is never a lifecycle receipt`() {
        assertThrows<IllegalArgumentException> {
            LifecycleReceipt(UUID.randomUUID().toString(), ApprovalStatus.APPROVED)
        }
    }

    @Test
    fun `a restored proposal process replays only the same staff target operation and draft`(): Unit = runBlocking {
        val operator = identity(makerId, "person-a")
        val key = "staff-queue"
        val path = "/api/v1/accounts/$target/lifecycle-proposals/freeze"
        val scope = IdempotencyScope("account-lifecycle", makerId.toString())
        val retention = IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS
        var recorded: IdempotencyRecord? = null
        coEvery { keys.reserve(scope, key, any(), retention) } answers {
            val result = recorded
            when {
                result == null -> ReserveResult.Reserved
                result.requestHash == arg<String>(2) -> ReserveResult.Replay(result)
                else -> ReserveResult.Mismatch
            }
        }
        coEvery { keys.save(scope, key, any(), any(), any(), retention) } answers {
            recorded = IdempotencyRecord(key, arg(3), arg(4), OffsetDateTime.now(clock), arg(2))
        }
        val accepted = replay.replay(operator, key, path, draft, 202) {
            maker.propose(action, target, draft) { revision }
        }
        val restored = IndependentProposalGuard(mapper, keys, "account-lifecycle", clock)
        val duplicate = restored.replay(operator, key, path, draft, 202) { error("must not dispatch") }
        val json = duplicate.entity as String
        assertThat(duplicate.status).isEqualTo(202)
        assertThat(duplicate.getHeaderString("X-Idempotency-Replayed")).isEqualTo("true")
        assertThat(json).isEqualTo(mapper.writeValueAsString(accepted.entity))
        assertThat(json).doesNotContain(draft.reason, "person-a", target.toString(), makerId.toString())
        assertThat(store.created).hasSize(1)

        for ((route, changed) in listOf(
            path to draft.copy(reason = "DIFFERENT"),
            path to draft.copy(revision = "10"),
            path.replace("freeze", "close") to draft,
            path.replace(target.toString(), checkerId.toString()) to draft,
        )) {
            assertThrows<IdempotencyKeyReusedException> {
                runBlocking { restored.replay(operator, key, route, changed, 202) { error("must not dispatch") } }
            }
        }
        assertThat(store.created).hasSize(1)
    }

    @Test
    fun `unauthorized or invalid retries cannot even look up a receipt`(): Unit = runBlocking {
        val user = identity(makerId, "person-a")
        for (invalid in listOf(null, " ", "two keys", "case/1", "x".repeat(129))) {
            assertThrows<BadRequestException> {
                runBlocking { replay.replay(user, invalid, action, draft, 202) { error("invalid key") } }
            }
        }
        for (invalid in listOf(identity(makerId, null), identity(makerId, "person-a", 301L))) {
            assertThrows<ForbiddenException> {
                runBlocking { replay.replay(invalid, "retry", action, draft, 202) { error("invalid staff") } }
            }
        }
        coVerify(exactly = 0) { keys.reserve(any<IdempotencyScope>(), any(), any(), any()) }
    }

    @Test
    fun `uncertain queue acknowledgement never releases its reservation`() {
        val user = identity(makerId, "person-a")
        val scope = IdempotencyScope("account-lifecycle", makerId.toString())
        val ttl = IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS
        coEvery { keys.reserve(scope, "ambiguous", any(), ttl) } returnsMany
            listOf(ReserveResult.Reserved, ReserveResult.InFlight)
        assertThrows<IllegalStateException> {
            runBlocking { replay.replay(user, "ambiguous", action, draft, 202) { error("ack lost") } }
        }
        assertThrows<IdempotencyRequestInProgressException> {
            runBlocking { replay.replay(user, "ambiguous", action, draft, 202) { error("duplicate") } }
        }
        coVerify(exactly = 0) { keys.release(any<IdempotencyScope>(), any(), any()) }
    }

    @Test
    fun `maker never dispatches and a bound checker consumes only once`(): Unit = runBlocking {
        val receipt = maker.propose(action, target, draft) { revision }
        val id = receipt.approvalId
        assertThat(receipt.status).isEqualTo(ApprovalStatus.PENDING)
        assertThat(store.find(id)!!.status).isEqualTo(ApprovalStatus.PENDING)
        assertThat(maker.pending(setOf(action))).isEmpty()
        assertThat(checker.pending(setOf(action)).single().approvalId).isEqualTo(id)
        val evidence = checker.review(action, target, id)
        assertThat(evidence.reason).isEqualTo(draft.reason)
        val decision = LifecycleDecision(true, evidence.fingerprint)
        var calls = 0
        val result = checker.decide(evidence, decision, { revision }) {
            assertThat(it).isEqualTo(checkerId)
            assertThat(store.find(id)!!.status).isEqualTo(ApprovalStatus.EXECUTED)
            calls++
        }
        assertThat(result.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThrows<ClientErrorException> {
            runBlocking { checker.decide(evidence, decision, { revision }) { calls++ } }
        }
        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun `neither another account of the same person nor the same login can decide`(): Unit = runBlocking {
        val id = maker.propose(action, target, draft) { revision }.approvalId
        for (actor in listOf(maker, staff(makerId, "person-b"), staff(checkerId, "PERSON-A"))) {
            assertThrows<ForbiddenException> { runBlocking { actor.review(action, target, id) } }
        }
        assertThat(store.find(id)!!.status).isEqualTo(ApprovalStatus.PENDING)
    }

    @Test
    fun `maker and checker need a verified person and a fresh passkey session`(): Unit = runBlocking {
        val id = maker.propose(action, target, draft) { revision }.approvalId
        val invalid = listOf(
            staff(checkerId, null),
            staff(checkerId, "person-b", 301),
            staff(checkerId, "person-b", -1),
        )
        for (actor in invalid) {
            assertThrows<ForbiddenException> { runBlocking { actor.propose(action, target, draft) { revision } } }
            assertThrows<ForbiddenException> { runBlocking { actor.review(action, target, id) } }
        }
        assertThat(store.created).hasSize(1)
    }

    @Test
    fun `wrong action target revision reason or digest cannot consume a proposal`(): Unit = runBlocking {
        val stale = revision.copy(revision = "10")
        assertThrows<ClientErrorException> { runBlocking { maker.propose(action, target, draft) { stale } } }
        assertThat(store.created).isEmpty()
        val id = maker.propose(action, target, draft) { revision }.approvalId
        assertThrows<ClientErrorException> { runBlocking { checker.review(action, UUID.randomUUID(), id) } }
        assertThrows<ClientErrorException> { runBlocking { checker.review("operator.account.close", target, id) } }
        val review = checker.review(action, target, id)
        val decision = LifecycleDecision(true, review.fingerprint)
        val apply: suspend (UUID) -> Unit = { error("must not dispatch") }
        val changed = review.copy(reason = "CASE-456")
        val edited = decision.copy(fingerprint = "0".repeat(64))
        assertThrows<ClientErrorException> { runBlocking { checker.decide(changed, decision, { revision }, apply) } }
        assertThrows<ClientErrorException> { runBlocking { checker.decide(review, edited, { revision }, apply) } }
        assertThrows<ClientErrorException> { runBlocking { checker.decide(review, decision, { stale }, apply) } }
        assertThat(store.find(id)!!.status).isEqualTo(ApprovalStatus.PENDING)
        val denied = checker.decide(review, decision.copy(approve = false), { stale }, apply)
        assertThat(denied.status).isEqualTo(ApprovalStatus.REJECTED)
    }

    @Test
    fun `ambiguous dispatch is never replayed and generic grants are refused`(): Unit = runBlocking {
        val unrelated = store.create(action, target.toString(), makerId.toString())
        assertThrows<ClientErrorException> { runBlocking { checker.review(action, target, unrelated.id) } }
        val id = maker.propose(action, target, draft) { revision }.approvalId
        val review = checker.review(action, target, id)
        val decision = LifecycleDecision(true, review.fingerprint)
        var calls = 0
        assertThrows<IllegalStateException> {
            runBlocking {
                checker.decide(review, decision, { revision }) {
                    calls++
                    error("indeterminate result")
                }
            }
        }
        assertThrows<ClientErrorException> {
            runBlocking { checker.decide(review, decision, { revision }) { calls++ } }
        }
        assertThat(calls).isEqualTo(1)
    }
}
