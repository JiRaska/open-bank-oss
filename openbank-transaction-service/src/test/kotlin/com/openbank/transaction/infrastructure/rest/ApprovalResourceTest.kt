// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.approval.web.ApprovalResponse
import com.openbank.libs.approval.web.DecideApprovalRequest
import com.openbank.libs.approval.web.ReviewedDisposition
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal
import java.time.OffsetDateTime

/** Unit coverage for [ApprovalResource.decide] (ADR-0155) — the checker-id resolution and
 *  not-found branch, without booting a full @QuarkusTest. */
class ApprovalResourceTest {

    private val fingerprint = "b".repeat(64)
    private val reversal = PendingApproval(
        id = "appr-1",
        action = "transaction.reverse",
        resourceId = "txn-1",
        makerId = "maker",
        status = ApprovalStatus.PENDING,
        createdAt = OffsetDateTime.parse("2026-07-12T00:00:00Z"),
        makerActorKind = MakerActorKind.HUMAN,
        makerPersonId = "maker-person",
        requestFingerprint = fingerprint,
        summary = "action=transaction.reverse endpoint=POST resource=txn-1 args={}",
        tenant = "tenant-a",
    )

    private fun disposition(approve: Boolean) =
        ReviewedDisposition(approve, fingerprint, reversal.action, reversal.createdAt.toString())

    private fun resourceWith(store: ApprovalStore, principalName: String?): ApprovalResource {
        val principal = principalName?.let {
            mockk<Principal>().also { p -> every { p.name } returns it }
        }
        return withPrincipal(store, principal)
    }

    private fun withPrincipal(store: ApprovalStore, principal: Principal?): ApprovalResource {
        val resource = ApprovalResource(store)
        val identity = mockk<SecurityIdentity>()
        every { identity.principal } returns principal
        resource.identity = identity
        return resource
    }

    private fun staffMember(tenant: String?, person: String? = "checker-person"): JsonWebToken = mockk(relaxed = true) {
        every { name } returns "checker"
        every { subject } returns "checker-subject"
        every { getClaim<Any?>("preferred_username") } returns "checker"
        every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
        every { getClaim<Any?>("person_id") } returns person
        every { getClaim<Any?>("amr") } returns listOf("otp")
        every { getClaim<Any?>("tenant") } returns tenant
        every { getClaim<Any?>("client_id") } returns null
        every { getClaim<Any?>("clientId") } returns null
    }

    @Test
    fun `listPending returns the store's pending queue, oldest first, mapped to the response shape`(): Unit =
        runBlocking {
            val approval = PendingApproval(
                id = "appr-3",
                tenant = "tenant-a",
                action = "transaction.reverse",
                resourceId = "txn-3",
                makerId = "maker",
                status = ApprovalStatus.PENDING,
                createdAt = OffsetDateTime.parse("2026-08-19T00:00:00Z"),
            )
            val store = mockk<ApprovalStore>()
            coEvery { store.findPending(50) } returns listOf(
                approval,
                approval.copy(id = "other", tenant = "tenant-b"),
                approval.copy(id = "old", tenant = null),
            )

            val response = withPrincipal(store, staffMember("tenant-a")).listPending(50)

            assertThat(response.status).isEqualTo(200)
            @Suppress("UNCHECKED_CAST")
            val body = response.entity as List<ApprovalResponse>
            assertThat(body).hasSize(1)
            assertThat(body[0].id).isEqualTo("appr-3")
            assertThat(body[0].makerId).isEqualTo("maker")
        }

    @Test
    fun `listPending clamps an out-of-range limit into the 1 to 200 window`(): Unit = runBlocking {
        val store = mockk<ApprovalStore>()
        coEvery { store.findPending(200) } returns emptyList()

        resourceWith(store, "checker").listPending(500)

        io.mockk.coVerify { store.findPending(200) }
    }

    @Test
    fun `decide resolves the checker id from the security identity and returns the mapped response`(): Unit =
        runBlocking {
            val decidedAt = OffsetDateTime.parse("2026-07-12T00:00:00Z")
            val pending = reversal.copy(createdAt = decidedAt.minusHours(1))
            val approval = pending.copy(status = ApprovalStatus.APPROVED, decidedBy = "checker", decidedAt = decidedAt)
            val store = mockk<ApprovalStore>()
            val checker = staffMember("tenant-a")
            coEvery { store.find("appr-1") } returns pending
            coEvery { store.decideByPerson("appr-1", "checker", "checker-person", true) } returns approval

            val response = withPrincipal(store, checker).decide("appr-1", DecideApprovalRequest(approve = true))

            assertThat(response.status).isEqualTo(200)
            val body = response.entity as ApprovalResponse
            assertThat(body.id).isEqualTo("appr-1")
            assertThat(body.status).isEqualTo("APPROVED")
            assertThat(body.decidedBy).isEqualTo("checker")
        }

    @Test
    fun `decide falls back to anonymous when the security identity has no principal`(): Unit = runBlocking {
        val store = mockk<ApprovalStore>()
        coEvery { store.find("appr-2") } returns null
        coEvery { store.decide("appr-2", "anonymous", false) } returns null

        assertThatThrownBy {
            runBlocking { resourceWith(store, null).decide("appr-2", DecideApprovalRequest(approve = false)) }
        }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `decide throws NotFoundException when the store finds no matching pending approval`(): Unit = runBlocking {
        val store = mockk<ApprovalStore>()
        coEvery { store.find("missing") } returns null
        coEvery { store.decide("missing", "checker", true) } returns null

        assertThatThrownBy {
            runBlocking { resourceWith(store, "checker").decide("missing", DecideApprovalRequest(approve = true)) }
        }.isInstanceOf(NotFoundException::class.java)
            .hasMessageContaining("missing")
    }

    @Test
    fun `the maker cannot approve their own request through this endpoint`() {
        val maker = "maker"
        val guarding = mockk<ApprovalStore>()
        coEvery { guarding.find("appr-1") } returns null
        coEvery { guarding.decide("appr-1", maker, any()) } throws SelfApprovalNotAllowedException(maker)

        assertThatThrownBy {
            runBlocking { resourceWith(guarding, maker).decide("appr-1", DecideApprovalRequest(approve = true)) }
        }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
    }

    @Test
    fun `same tenant inspection is read only and a separate decision records the independent staff member`(): Unit =
        runBlocking {
            val store = mockk<ApprovalStore>()
            coEvery { store.find(reversal.id) } returns reversal
            val api = withPrincipal(store, staffMember("tenant-a"))
            assertThat(api.inspectApproval(reversal.id).status).isEqualTo(200)
            coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
            coEvery { store.decideByPerson(reversal.id, "checker", "checker-person", true) } returns
                reversal.copy(
                    status = ApprovalStatus.APPROVED,
                    decidedBy = "checker",
                    decidedAt = reversal.createdAt.plusMinutes(1),
                )

            assertThat(api.reviewedDecision(reversal.id, disposition(true)).status).isEqualTo(200)
            coVerify(exactly = 1) { store.decideByPerson(reversal.id, "checker", "checker-person", true) }
            coVerify(exactly = 0) { store.markExecuted(any()) }
        }

    @Test
    fun `same tenant never lets the maker use a second login to vote on the reversal`() {
        val store = mockk<ApprovalStore>()
        val api = withPrincipal(store, staffMember("tenant-a", person = reversal.makerPersonId))
        coEvery { store.find(reversal.id) } returns reversal
        for (approve in listOf(true, false)) {
            assertThatThrownBy { runBlocking { api.decide(reversal.id, DecideApprovalRequest(approve)) } }
                .isInstanceOf(ForbiddenException::class.java)
            assertThatThrownBy { runBlocking { api.reviewedDecision(reversal.id, disposition(approve)) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.decide(any(), any(), any()) }
    }

    @Test
    fun `neither native PATCH records a cross-tenant vote or accepts missing ownership`() {
        val store = mockk<ApprovalStore>()
        val attempts = listOf(
            "tenant-a" to staffMember("tenant-b"),
            "tenant-a" to staffMember(null),
            null to staffMember("tenant-a"),
            "tenant-a" to staffMember("tenant-a", person = null),
        )
        for ((owner, checker) in attempts) {
            coEvery { store.find(reversal.id) } returns reversal.copy(tenant = owner)
            coEvery { store.findPending(50) } returns listOf(reversal.copy(tenant = owner))
            val api = withPrincipal(store, checker)
            val queue = runBlocking { api.listPending(50) }
            assertThat(queue.entity as List<*>).isEmpty()
            assertThatThrownBy { runBlocking { api.inspectApproval(reversal.id) } }
                .isInstanceOf(ForbiddenException::class.java)
            for (approve in listOf(true, false)) {
                val review = disposition(approve)
                assertThatThrownBy { runBlocking { api.decide(reversal.id, DecideApprovalRequest(approve)) } }
                    .isInstanceOf(ForbiddenException::class.java)
                assertThatThrownBy { runBlocking { api.reviewedDecision(reversal.id, review) } }
                    .isInstanceOf(ForbiddenException::class.java)
            }
        }
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.decide(any(), any(), any()) }
    }
}
