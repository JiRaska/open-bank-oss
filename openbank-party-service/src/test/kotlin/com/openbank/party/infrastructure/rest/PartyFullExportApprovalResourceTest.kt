// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.approval.web.ApprovalResponse
import com.openbank.libs.approval.web.DecideApprovalRequest
import com.openbank.libs.authz.Authorize
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

/** Requests for a complete record and the operators' queue share one store, but nobody sees both by one endpoint. */
class PartyFullExportApprovalResourceTest {

    private val export = pending("export-1", PartyStaffExportResource.ACTION)
    private val merge = pending("merge-1", "party.merge")
    private val approve = DecideApprovalRequest(approve = true)

    private val store = mockk<ApprovalStore> {
        coEvery { findPending(any()) } answers { listOf(export, merge).take(firstArg()) }
        coEvery { find(any()) } answers { listOf(export, merge).firstOrNull { it.id == firstArg<String>() } }
        coEvery { decide(any(), any(), any()) } answers {
            val checker = secondArg<String>()
            if (checker == MAKER) throw SelfApprovalNotAllowedException(checker)
            export.copy(id = firstArg(), status = ApprovalStatus.APPROVED, decidedBy = checker)
        }
        coEvery { decideByPerson(any(), any(), any(), any()) } answers {
            val checker = secondArg<String>()
            if (checker == MAKER || thirdArg<String?>() == MAKER_PERSON) throw SelfApprovalNotAllowedException(checker)
            export.copy(id = firstArg(), status = ApprovalStatus.APPROVED, decidedBy = checker)
        }
    }

    init {
        coEvery { store.decideByPersonInRoles(any(), any(), any(), any(), any()) } answers {
            val checker = secondArg<String>()
            if (checker == MAKER || thirdArg<String?>() == MAKER_PERSON) throw SelfApprovalNotAllowedException(checker)
            export.copy(id = firstArg(), status = ApprovalStatus.APPROVED, decidedBy = checker)
        }
    }

    private fun pending(id: String, action: String) = PendingApproval(
        id = id,
        action = action,
        resourceId = "party-1",
        makerId = MAKER,
        status = ApprovalStatus.PENDING,
        createdAt = OffsetDateTime.parse("2026-12-01T10:00:00Z"),
        makerPersonId = MAKER_PERSON,
    )

    private fun session(
        username: String,
        client: String = "openbank-admin-ui",
        person: String? = "EMP-2",
        roles: Set<String> = setOf("ROLE_DPO", "ROLE_OPERATOR"),
    ) = mockk<SecurityIdentity> {
        every { hasRole(any()) } answers { firstArg<String>() in roles }
        every { principal } returns mockk<JsonWebToken> {
            every { name } returns username
            every { subject } returns "staff-1"
            every { getClaim<Any?>(any<String>()) } returns null
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("person_id") } returns person
            every { getClaim<Any?>("preferred_username") } returns username
        }
    }

    private fun exports(identity: SecurityIdentity = session("dpo.second")) =
        PartyFullExportApprovalResource(store).also { it.identity = identity }

    private fun operators(person: String? = "EMP-3") =
        ApprovalResource(store).also { it.identity = session("operator.one", person = person) }

    private fun ids(response: Response) = (response.entity as List<*>).map { (it as ApprovalResponse).id }

    @Test
    fun `each queue lists only its own requests, whatever the limit`(): Unit = runBlocking {
        assertThat(ids(exports().listPending(50))).containsExactly("export-1")
        assertThat(ids(operators().listPending(50))).containsExactly("merge-1")
        // The export is the older one and fills a page of one.
        assertThat(ids(operators().listPending(1))).containsExactly("merge-1")
    }

    @Test
    fun `requests of one queue never hide the other, however many are open`(): Unit = runBlocking {
        val merges = (1..450).map { pending("merge-$it", "party.merge") }
        val exports = (1..450).map { pending("export-$it", PartyStaffExportResource.ACTION) }

        coEvery { store.findPending(any()) } answers { (merges + export).take(firstArg()) }
        assertThat(ids(exports().listPending(50))).containsExactly("export-1")
        assertThat(ids(operators().listPending(1000))).isEqualTo(merges.take(200).map { it.id })

        coEvery { store.findPending(any()) } answers { (exports + merge).take(firstArg()) }
        assertThat(ids(operators().listPending(1))).containsExactly("merge-1")
        assertThat(ids(exports().listPending(3))).containsExactly("export-1", "export-2", "export-3")
    }

    @Test
    fun `each queue decides only its own requests`(): Unit = runBlocking {
        assertThat(exports().decide("export-1", approve).status).isEqualTo(200)
        assertThat(operators().decide("merge-1", approve).status).isEqualTo(200)

        assertThatThrownBy { runBlocking { operators().decide("export-1", approve) } }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { runBlocking { exports().decide("merge-1", approve) } }
            .isInstanceOf(NotFoundException::class.java)
        // Only a role that may decide is recorded, not every role of the session.
        coVerify(exactly = 1) {
            store.decideByPersonInRoles("export-1", "dpo.second", "EMP-2", setOf("ROLE_DPO"), true)
        }
        coVerify(exactly = 1) { store.decideByPerson("merge-1", "operator.one", "EMP-3", true) }
        coVerify(exactly = 0) { store.decideByPerson("export-1", any(), any(), any()) }
        coVerify(exactly = 0) { store.decideByPersonInRoles("merge-1", any(), any(), any(), any()) }
    }

    @Test
    fun `an operator without a person id still decides only the operators' requests`(): Unit = runBlocking {
        assertThat(operators(person = null).decide("merge-1", approve).status).isEqualTo(200)
        assertThatThrownBy { runBlocking { operators(person = null).decide("export-1", approve) } }
            .isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `a second account of the requester cannot decide`() {
        assertThatThrownBy {
            runBlocking { exports(session("dpo.other-account", person = MAKER_PERSON)).decide("export-1", approve) }
        }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
    }

    @Test
    fun `a decision needs a verified person`() {
        listOf(true, false).forEach { approve ->
            assertThatThrownBy {
                runBlocking {
                    exports(session("dpo.second", person = null)).decide("export-1", DecideApprovalRequest(approve))
                }
            }.isInstanceOf(ForbiddenException::class.java)
        }
        coVerify(exactly = 0) { store.decide(any(), any(), any()) }
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.decideByPersonInRoles(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the requester cannot decide`() {
        assertThatThrownBy { runBlocking { exports(session(MAKER)).decide("export-1", approve) } }
            .isInstanceOf(SelfApprovalNotAllowedException::class.java)
    }

    @Test
    fun `a machine identity neither lists nor decides`() {
        val machine = exports(session("service-account-openbank-services", "openbank-services"))

        assertThatThrownBy { runBlocking { machine.listPending(50) } }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { runBlocking { machine.decide("export-1", approve) } }
            .isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { store.findPending(any()) }
        coVerify(exactly = 0) { store.decide(any(), any(), any()) }
    }

    @Test
    fun `only administrators and the DPO are admitted, with actions no general rule covers`() {
        val expected = mapOf(
            "listPending" to "party.gdprExport.approval.inspect",
            "decide" to "party.gdprExport.approval.decide",
        )
        expected.forEach { (name, action) ->
            val method = PartyFullExportApprovalResource::class.java.declaredMethods.single { it.name == name }
            assertThat(method.getAnnotation(RolesAllowed::class.java).value)
                .containsExactlyInAnyOrder("ROLE_ADMIN", "ROLE_DPO")
                .containsExactlyInAnyOrderElementsOf(PartyFullExportApprovalResource.DECIDING_ROLES)
            assertThat(method.getAnnotation(Authorize::class.java).action).isEqualTo(action)
        }
    }

    private companion object {
        const val MAKER = "dpo.first"
        const val MAKER_PERSON = "EMP-1"
    }
}
