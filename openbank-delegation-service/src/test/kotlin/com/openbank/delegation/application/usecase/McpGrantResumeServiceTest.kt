// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.McpGrantPausePort
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.application.port.out.ScaChallengeSnapshot
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

class McpGrantResumeServiceTest {

    private val now = OffsetDateTime.parse("2026-12-02T10:00:00Z")
    private val party = UUID.randomUUID()
    private val connection = UUID.randomUUID()
    private val challengeId = UUID.randomUUID()
    private val grants = mockk<DelegationRepository>()
    private val sca = mockk<ScaChallengeClient>()
    private val lifecycle = mockk<McpGrantPausePort>().also {
        coEvery { it.hasBankHold(any(), any()) } returns false
    }
    private val service = McpGrantResumeService(grants, sca, lifecycle)

    private fun grant(
        reason: String? = "mcp-anomaly-auto-pause:NEW_PAYEE_PROPOSAL_BURST",
        status: DelegationStatus = DelegationStatus.SUSPENDED,
        grantor: UUID = party,
        conn: UUID = connection,
        revision: Long = 3,
    ) = DelegationGrant(
        grantorPartyId = grantor,
        granteePartyId = DelegationGrant.mcpClientGranteeId("client-a"),
        granteeType = DelegationGranteeType.MCP_CLIENT,
        granteeClientId = "client-a",
        granteeKeyThumbprint = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs",
        mcpConnectionId = conn,
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = UUID.randomUUID(),
        capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
        validFrom = now,
        validTo = now.plusDays(30),
        status = status,
        lifecycleRevision = revision,
        createdAt = now,
        updatedAt = now,
        closedReason = reason,
    )

    private fun challenge(purpose: String = "MCP_CLIENT_RESUME", owner: UUID = party) =
        ScaChallengeSnapshot(challengeId, owner, purpose, "COMPLETED")

    @Test
    fun `an auto-paused connection resumes after its own linked challenge is spent`() = runBlocking<Unit> {
        val g = grant()
        coEvery { grants.findByGrantorId(party) } returns listOf(g)
        coEvery { sca.getChallenge(challengeId) } returns challenge()
        coEvery { sca.consumeChallenge(any(), any(), any(), any(), any()) } returns challenge()
        coEvery { lifecycle.resumeAutoPaused(party, mapOf(g.id to 3L)) } returns true
        val context = service.context(party, connection)

        service.resume(party, connection, challengeId)

        assertThat(context.approvalRequestId).isEqualTo("mcp-resume:$connection")
        assertThat(context.patterns).containsExactly("NEW_PAYEE_PROPOSAL_BURST")
        coVerify(exactly = 1) {
            sca.consumeChallenge(challengeId, party, null, "mcp-resume:$connection", context.payloadSha256)
        }
        coVerify(exactly = 1) { lifecycle.resumeAutoPaused(party, mapOf(g.id to 3L)) }
    }

    @Test
    fun `an operator or kill-switch suspension is not customer-resumable`() {
        coEvery { grants.findByGrantorId(party) } returns listOf(grant(reason = "operator kill switch"))
        assertThatThrownBy { runBlocking { service.resume(party, connection, challengeId) } }
            .isInstanceOf(McpResumeNotAvailableException::class.java)
        coVerify(exactly = 0) { sca.consumeChallenge(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { lifecycle.resumeAutoPaused(any(), any()) }
    }

    @Test
    fun `an auto-pause the bank has since taken over, or a kill switch on the connection, is not resumable`() {
        coEvery { grants.findByGrantorId(party) } returns listOf(grant())
        coEvery { lifecycle.hasBankHold(party, connection) } returns true
        assertThatThrownBy { runBlocking { service.context(party, connection) } }
            .isInstanceOf(McpResumeNotAvailableException::class.java)
        assertThatThrownBy { runBlocking { service.resume(party, connection, challengeId) } }
            .isInstanceOf(McpResumeNotAvailableException::class.java)
        coVerify(exactly = 0) { sca.consumeChallenge(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { lifecycle.resumeAutoPaused(any(), any()) }
    }

    @Test
    fun `another customer's connection reads as not found`() {
        coEvery { grants.findByGrantorId(party) } returns listOf(grant(conn = UUID.randomUUID()))
        assertThatThrownBy { runBlocking { service.context(party, connection) } }
            .isInstanceOf(McpResumeNotAvailableException::class.java)
    }

    @Test
    fun `a challenge for another purpose or party is refused before it is spent`() {
        coEvery { grants.findByGrantorId(party) } returns listOf(grant())
        listOf(challenge(purpose = "DELEGATION_GRANT"), challenge(owner = UUID.randomUUID())).forEach { ch ->
            coEvery { sca.getChallenge(challengeId) } returns ch
            assertThatThrownBy { runBlocking { service.resume(party, connection, challengeId) } }
                .isInstanceOf(DelegationScaException::class.java)
        }
        coVerify(exactly = 0) { sca.consumeChallenge(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { lifecycle.resumeAutoPaused(any(), any()) }
    }

    @Test
    fun `a linking mismatch at sca-service reinstates nothing`() {
        coEvery { grants.findByGrantorId(party) } returns listOf(grant())
        coEvery { sca.getChallenge(challengeId) } returns challenge()
        coEvery { sca.consumeChallenge(any(), any(), any(), any(), any()) } throws IllegalStateException("409")
        assertThatThrownBy { runBlocking { service.resume(party, connection, challengeId) } }
            .isInstanceOf(DelegationScaException::class.java)
        coVerify(exactly = 0) { lifecycle.resumeAutoPaused(any(), any()) }
    }

    @Test
    fun `a grant that moved after the approval makes the whole resume a conflict`() {
        val g = grant()
        coEvery { grants.findByGrantorId(party) } returns listOf(g)
        coEvery { sca.getChallenge(challengeId) } returns challenge()
        coEvery { sca.consumeChallenge(any(), any(), any(), any(), any()) } returns challenge()
        coEvery { lifecycle.resumeAutoPaused(any(), any()) } returns false
        assertThatThrownBy { runBlocking { service.resume(party, connection, challengeId) } }
            .isInstanceOf(McpResumeConflictException::class.java)
    }

    @Test
    fun `a re-pause changes the payload, so an approval for the earlier pause cannot release it`() {
        val first = grant(revision = 3)
        val again = first.copy(lifecycleRevision = 5)
        assertThat(McpGrantResumeService.payloadSha256(connection, listOf(first)))
            .isNotEqualTo(McpGrantResumeService.payloadSha256(connection, listOf(again)))
        assertThat(McpGrantResumeService.payloadSha256(connection, listOf(first)))
            .isNotEqualTo(McpGrantResumeService.payloadSha256(UUID.randomUUID(), listOf(first)))
    }
}
