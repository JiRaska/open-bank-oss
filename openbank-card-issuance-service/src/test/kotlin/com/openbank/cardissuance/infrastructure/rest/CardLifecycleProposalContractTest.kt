// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardissuance.infrastructure.rest

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.cardissuance.application.port.`in`.CardUseCase
import com.openbank.cardissuance.domain.model.Card
import com.openbank.cardissuance.domain.model.CardStatus
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.LifecycleDecision
import com.openbank.libs.approval.web.LifecycleDraft
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.ReserveResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.security.Principal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class CardLifecycleProposalContractTest {
    private val service = mockk<CardUseCase>()
    private val store = mockk<ApprovalStore>()
    private val keys = mockk<IdempotencyStore> {
        coEvery { reserve(any<IdempotencyScope>(), any(), any(), any()) } returns ReserveResult.Reserved
        coEvery { save(any<IdempotencyScope>(), any(), any(), any(), any(), any()) } returns Unit
    }
    private val now = Instant.parse("2026-06-22T10:20:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val target = UUID.randomUUID()
    private val maker = UUID.randomUUID()
    private val checker = UUID.randomUUID()
    private val id = UUID.randomUUID()
    private lateinit var row: PendingApproval

    private fun staff(subjectId: UUID, person: String?, authAge: Long = 0L): SecurityIdentity {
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

    private fun resource(identity: SecurityIdentity) =
        CardLifecycleProposalResource(service, store, keys, jacksonObjectMapper(), identity, clock)

    private fun mockCommand() {
        val active = mockk<Card>()
        every { active.status } returns CardStatus.ACTIVE
        every { active.lifecycleVersion } returns 1L
        every { active.block(any(), any()).status } returns CardStatus.BLOCKED
        coEvery { service.getCard(target) } returns active
        coEvery { service.blockCard(any()) } returns active
    }

    private fun stubPending() {
        coEvery { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) } answers {
            val binding = arg<ApprovalRequestBinding>(5)
            row = PendingApproval(
                id.toString(),
                firstArg(),
                target.toString(),
                maker.toString(),
                ApprovalStatus.PENDING,
                OffsetDateTime.now(clock),
                requestFingerprint = binding.fingerprint,
                summary = binding.summary,
                makerActorKind = MakerActorKind.HUMAN,
                makerPersonId = "person-a",
            )
            row
        }
        coEvery { store.find(id.toString()) } answers { row }
        coEvery { store.decideByPerson(id.toString(), checker.toString(), "person-b", any()) } answers {
            val result = if (arg<Boolean>(3)) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED
            row.copy(status = result, decidedBy = checker.toString()).also { row = it }
        }
        coEvery { store.markExecuted(id.toString()) } answers {
            row.copy(status = ApprovalStatus.EXECUTED).also { row = it }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `maker queues and an independent checker votes on the exact proposal`(approve: Boolean): Unit = runBlocking {
        stubPending()
        mockCommand()
        val proposer = resource(staff(maker, "person-a"))
        assertThrows<BadRequestException> {
            runBlocking { proposer.proposeBlock(target, null, LifecycleDraft("CASE", "1")) }
        }
        coVerify(exactly = 0) { keys.reserve(any<IdempotencyScope>(), any(), any(), any()) }
        val queued = proposer.proposeBlock(target, "operator-ticket", LifecycleDraft("CASE", "1"))
        assertThat(queued.status).isEqualTo(202)
        coVerify(exactly = 0) { service.blockCard(any()) }

        val sameHuman = resource(staff(UUID.randomUUID(), "person-a"))
        assertThrows<ForbiddenException> { runBlocking { sameHuman.review(target, "block", id) } }
        assertThrows<ForbiddenException> {
            runBlocking { sameHuman.decideBlock(target, id, LifecycleDecision(true, "wrong")) }
        }
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }

        val other = resource(staff(checker, "person-b"))
        val review = other.review(target, "block", id)
        val decision = LifecycleDecision(approve, review.fingerprint)
        val receipt = other.decideBlock(target, id, decision)
        assertThat(receipt.status.name).isEqualTo(if (approve) "EXECUTED" else "REJECTED")
        val expected = if (approve) 1 else 0
        coVerify(exactly = expected) { service.blockCard(match { it.expectedVersion == 1L && it.reason == "CASE" }) }
        coVerify(exactly = expected) { store.markExecuted(id.toString()) }
    }

    @Test
    fun `every lifecycle route is documented and both edges require the native write scope`() {
        val resource = CardLifecycleProposalResource::class.java
        val root = resource.getAnnotation(Path::class.java).value
        assertThat(root).isEqualTo("/api/v1/cards")
        val routes = resource.methods.filter { it.isAnnotationPresent(Path::class.java) }
        assertThat(routes).hasSize(7)
        val spec = File("src/main/resources/openapi.yaml").readText()
        for (method in routes) {
            val path = method.getAnnotation(Path::class.java).value
            val section = spec.substringAfter("  $root$path:\n", "").substringBefore("\n  /")
            val roles = method.getAnnotation(RolesAllowed::class.java).value.toSet()
            assertThat(roles).contains("ROLE_ADMIN").doesNotContain("ROLE_API", "ROLE_DEMO")
            val action = method.getAnnotation(Authorize::class.java).action
            when {
                method.isAnnotationPresent(GET::class.java) -> assertThat(section).contains("    get:")

                method.isAnnotationPresent(POST::class.java) -> {
                    assertThat(section).contains("    post:", "LifecycleDraft", "'202':", "Idempotency-Key")
                    assertThat(method.parameterAnnotations.flatten().filterIsInstance<HeaderParam>().single().value)
                        .isEqualTo("Idempotency-Key")
                    assertThat(action).isEqualTo("card." + path.substringAfterLast('/'))
                }

                method.isAnnotationPresent(PATCH::class.java) -> {
                    assertThat(section).contains("    patch:", "LifecycleDecision", "'200':")
                    assertThat(action).isEqualTo("card." + path.substringBeforeLast('/').substringAfterLast('/'))
                }

                else -> error("Unexpected verb on $path")
            }
        }
        assertThat(spec).contains(
            "required: [revision, reason]",
            "required: [approve, fingerprint]",
            "required: [approvalId, action, resourceId, makerId, fingerprint, state, reason]",
        )
    }
}
