// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.observability.DomainMetrics
import com.openbank.sca.application.port.`in`.ConsumeScaCommand
import com.openbank.sca.application.port.`in`.InitiateScaCommand
import com.openbank.sca.application.port.`in`.RecordDeviceDecisionCommand
import com.openbank.sca.application.port.out.DeviceAssertionVerifier
import com.openbank.sca.application.port.out.EnrolledDeviceRepository
import com.openbank.sca.application.port.out.ScaChallengeRepository
import com.openbank.sca.application.port.out.ScaDecisionStore
import com.openbank.sca.application.port.out.ScaIdempotencyStore
import com.openbank.sca.domain.model.ConsumerScope
import com.openbank.sca.domain.model.DeviceDecisionType
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.EnrolledDevice
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import com.openbank.sca.domain.model.SignatureAlgorithm
import com.openbank.sca.domain.model.dynamicLinkingPayload
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * MCP_CLIENT_RESUME (ADR-0384 D5 follow-up): the customer's SCA approval to resume an MCP
 * connection the bank auto-paused. Each test names the rule whose removal makes it fail.
 */
class McpClientResumeScaTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-17T10:00:00Z"), ZoneOffset.UTC)
    private val now = OffsetDateTime.now(clock)
    private val partyId = UUID.randomUUID()

    private val challenges = ConcurrentHashMap<UUID, ScaChallenge>()
    private val keys = ConcurrentHashMap<String, UUID>()
    private val pushed = mutableListOf<String>()

    private val repository = mockk<ScaChallengeRepository>().also { repo ->
        coEvery { repo.save(any()) } answers { firstArg<ScaChallenge>().also { challenges[it.id] = it } }
        coEvery { repo.findById(any()) } answers { challenges[firstArg()] }
        coEvery { repo.markConsumed(any()) } answers {
            val id = firstArg<UUID>()
            val ch = challenges[id]
            if (ch == null || ch.consumedAt != null) {
                false
            } else {
                challenges[id] = ch.copy(consumedAt = now)
                true
            }
        }
    }
    private val idempotencyStore = mockk<ScaIdempotencyStore>().also { store ->
        coEvery { store.get(any()) } answers { keys[firstArg()]?.toString() }
        coEvery { store.save(any(), any(), any()) } answers { keys[firstArg()] = secondArg() }
    }
    private val decisionStore = mockk<ScaDecisionStore>().also { store ->
        coEvery { store.find(any()) } returns null
        coEvery { store.record(any(), any()) } returns true
    }
    private val devices = mockk<EnrolledDeviceRepository>()
    private val verifier = mockk<DeviceAssertionVerifier>().also {
        every { it.verify(any(), any(), any(), any()) } returns true
    }
    private val guard = mockk<NotificationDispatchGuard>().also { g ->
        coEvery { g.sendPushNotification(any(), any(), any(), any()) } answers { pushed += thirdArg<String>() }
    }

    private val service = ScaService(
        repository = repository,
        otpGenerator = mockk(),
        otpStore = mockk(),
        notificationDispatchGuard = guard,
        idempotencyStore = idempotencyStore,
        enrolledDeviceRepository = devices,
        decisionStore = decisionStore,
        assertionVerifier = verifier,
        partyTypeLookup = mockk(),
        objectMapper = ObjectMapper(),
        metrics = mockk<DomainMetrics>(relaxed = true),
        idempotencyTtlSeconds = 300L,
        clock = clock,
    )

    private val connection = "mcp-resume:3f1c2a4e-0000-4000-8000-000000000001"

    // Rule: requireMcpResumeLinking — bound to one connection and a payload hash, nothing else.
    @Test
    fun `initiate without a well-formed resume binding is refused before a challenge exists`() {
        listOf(
            null,
            linking(requestId = null),
            linking(sha = null),
            linking(sha = "not-hex"),
            linking(requestId = "mcp-resume:not-a-uuid"),
            linking(requestId = "resume-123"),
            linking().copy(amount = "10.00", currency = "CZK", creditorIban = "CZ00"),
        ).forEach { dl ->
            assertThatThrownBy { runBlocking { service.initiate(command(dl)) } }
                .`as`(dl.toString())
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(challenges).isEmpty()
    }

    // Rule: the mcp-resume: prefix is reserved to MCP_CLIENT_RESUME.
    @Test
    fun `no other purpose may initiate with an mcp-resume id`() {
        ScaPurpose.entries.filter { it != ScaPurpose.MCP_CLIENT_RESUME && it != ScaPurpose.MCP_CLIENT_CONNECT }
            .forEach { purpose ->
                assertThatThrownBy { runBlocking { service.initiate(command(linking()).copy(purpose = purpose)) } }
                    .`as`(purpose.name)
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
        assertThat(challenges).isEmpty()
    }

    // Rule: STATIC_PUSH_MESSAGES has a neutral entry for the purpose.
    @Test
    fun `a well-formed resume challenge is raised by the general initiator and pushed`(): Unit = runBlocking {
        val ch = service.initiate(command(linking()))
        assertThat(ch.purpose).isEqualTo(ScaPurpose.MCP_CLIENT_RESUME)
        assertThat(pushed).hasSize(1)
    }

    // Rule: dynamic linking at consume — another connection or another pause hash does not spend it.
    @Test
    fun `consume must state exactly the signed connection and payload, and a mismatch does not burn it`(): Unit =
        runBlocking {
            val ch = service.initiate(command(linking()))
            challenges[ch.id] = ch.copy(status = ScaStatus.COMPLETED, completedAt = now)
            listOf(
                connection.replace("0001", "0002") to "d".repeat(64),
                connection to "e".repeat(64),
                null to null,
            ).forEach { (id, sha) ->
                assertThatThrownBy { runBlocking { service.consume(consume(ch.id, id, sha)) } }
                    .isInstanceOf(ScaDynamicLinkingMismatchException::class.java)
            }
            assertThat(challenges.getValue(ch.id).consumedAt).isNull()
            service.consume(consume(ch.id, connection, "d".repeat(64)))
            assertThat(challenges.getValue(ch.id).consumedAt).isNotNull()
        }

    // Rule: REQUEST_LINKED_PURPOSES contains MCP_CLIENT_RESUME — the device signs what it was shown.
    @Test
    fun `the device signs the resume purpose, connection and payload hash`(): Unit = runBlocking {
        val ch = service.initiate(command(linking()))
        val signed = String(ch.dynamicLinkingPayload(DeviceDecisionType.APPROVED), Charsets.UTF_8)
        assertThat(signed).isEqualTo("${ch.id}|APPROVED|MCP_CLIENT_RESUME|$connection|${"d".repeat(64)}")
    }

    // Rule: the verifier is fed the request-linked payload, so a signature over another hash fails.
    @Test
    fun `a signature over a different payload hash is refused and nothing is recorded`(): Unit = runBlocking {
        val ch = service.initiate(command(linking()))
        val old = device(enrolledAgo = Duration.ofDays(30), credentialId = "old")
        coEvery { devices.findByCredentialId("old") } returns old
        val shownElsewhere = "${ch.id}|APPROVED|MCP_CLIENT_RESUME|$connection|${"e".repeat(64)}"
        every { verifier.verify(any(), any(), any(), any()) } answers {
            String(thirdArg<ByteArray>(), Charsets.UTF_8) == shownElsewhere
        }
        assertThatThrownBy {
            runBlocking {
                service.recordDecision(RecordDeviceDecisionCommand(ch.id, "old", DeviceDecisionType.APPROVED, "sig"))
            }
        }.isInstanceOf(InvalidDeviceAssertionException::class.java)
        coVerify(exactly = 0) { decisionStore.record(any(), any()) }

        // ...and a signature over exactly what was shown is accepted.
        val shown = "${ch.id}|APPROVED|MCP_CLIENT_RESUME|$connection|${"d".repeat(64)}"
        every { verifier.verify(any(), any(), any(), any()) } answers {
            String(thirdArg<ByteArray>(), Charsets.UTF_8) == shown
        }
        service.recordDecision(RecordDeviceDecisionCommand(ch.id, "old", DeviceDecisionType.APPROVED, "sig"))
        coVerify(exactly = 1) { decisionStore.record(any(), any()) }
    }

    // Rule: DEVICE_AGE_GATED_PURPOSES contains MCP_CLIENT_RESUME (anti account-takeover).
    @Test
    fun `a device enrolled less than 72 h ago cannot lift a pause, an older one can`(): Unit = runBlocking {
        val ch = service.initiate(command(linking()))
        val young = device(enrolledAgo = Duration.ofHours(72).minusMinutes(1), credentialId = "young")
        coEvery { devices.findByCredentialId("young") } returns young
        assertThatThrownBy {
            runBlocking {
                service.recordDecision(RecordDeviceDecisionCommand(ch.id, "young", DeviceDecisionType.APPROVED, "sig"))
            }
        }.isInstanceOf(DeviceTooRecentlyEnrolledException::class.java)
        coVerify(exactly = 0) { decisionStore.record(any(), any()) }

        val old = device(enrolledAgo = Duration.ofHours(72), credentialId = "old")
        coEvery { devices.findByCredentialId("old") } returns old
        service.recordDecision(RecordDeviceDecisionCommand(ch.id, "old", DeviceDecisionType.APPROVED, "sig"))
        coVerify(exactly = 1) { decisionStore.record(any(), any()) }
    }

    private fun device(enrolledAgo: Duration, credentialId: String) = EnrolledDevice(
        partyId = partyId,
        credentialId = credentialId,
        publicKeySpkiB64 = "pk",
        algorithm = SignatureAlgorithm.ES256,
        createdAt = now.minus(enrolledAgo),
    )

    private fun command(dl: DynamicLinkingData?) = InitiateScaCommand(
        partyId = partyId,
        purpose = ScaPurpose.MCP_CLIENT_RESUME,
        preferredMethod = null,
        dynamicLinkingData = dl,
        redirectUrl = null,
        scope = ConsumerScope.General,
    )

    private fun linking(requestId: String? = connection, sha: String? = "d".repeat(64)) =
        DynamicLinkingData(null, null, null, null, null, approvalRequestId = requestId, payloadSha256 = sha)

    private fun consume(id: UUID, requestId: String?, sha: String?) = ConsumeScaCommand(
        challengeId = id,
        expectedPartyId = partyId,
        amount = null,
        currency = null,
        creditor = null,
        approvalRequestId = requestId,
        payloadSha256 = sha,
        scope = ConsumerScope.General,
    )
}
