// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.InMemoryApprovalStore
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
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

    private fun staff(subjectId: UUID, person: String?, authAge: Long = 0L): OperatorLifecycle {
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
        return OperatorLifecycle(store, mapper, Clock.fixed(now, ZoneOffset.UTC), human)
    }

    private val maker by lazy { staff(makerId, "person-a") }
    private val checker by lazy { staff(checkerId, "person-b") }

    @Test
    fun `maker never dispatches and a bound checker consumes only once`(): Unit = runBlocking {
        val receipt = maker.propose(action, target, draft) { revision }
        val id = receipt.approvalId
        assertThat(receipt.status).isEqualTo(LifecycleOutcome.PENDING)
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
        assertThat(result.status).isEqualTo(LifecycleOutcome.EXECUTED)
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
        assertThat(denied.status).isEqualTo(LifecycleOutcome.REJECTED)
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
