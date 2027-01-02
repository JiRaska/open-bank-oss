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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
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

    @Test
    fun `listPending returns the store's pending queue, oldest first, mapped to the response shape`(): Unit =
        runBlocking {
            val approval = PendingApproval(
                id = "appr-3",
                action = "transaction.reverse",
                resourceId = "txn-3",
                makerId = "maker",
                status = ApprovalStatus.PENDING,
                createdAt = OffsetDateTime.parse("2026-08-19T00:00:00Z"),
            )
            val store = mockk<ApprovalStore>()
            coEvery { store.findPending(50) } returns listOf(approval)

            val response = resourceWith(store, "checker").listPending(50)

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
            val pending = PendingApproval(
                id = "appr-1",
                action = "transaction.reverse",
                resourceId = "txn-1",
                makerId = "maker",
                status = ApprovalStatus.PENDING,
                createdAt = decidedAt.minusHours(1),
                makerActorKind = MakerActorKind.HUMAN,
                makerPersonId = "maker-person",
                requestFingerprint = "a".repeat(64),
                summary = "action=transaction.reverse endpoint=POST resource=txn-1 args={}",
            )
            val approval = pending.copy(status = ApprovalStatus.APPROVED, decidedBy = "checker", decidedAt = decidedAt)
            val store = mockk<ApprovalStore>()
            val checker = mockk<JsonWebToken>(relaxed = true) {
                every { name } returns "checker"
                every { subject } returns "checker-subject"
                every { getClaim<Any?>("preferred_username") } returns "checker"
                every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
                every { getClaim<Any?>("person_id") } returns "checker-person"
                every { getClaim<Any?>("amr") } returns listOf("otp")
                every { getClaim<Any?>("client_id") } returns null
                every { getClaim<Any?>("clientId") } returns null
            }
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
}
