// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.agent.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.agent.application.port.out.CreditOfficerBriefRepository
import com.openbank.agent.application.port.out.LendingOfficerReadPort
import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.model.ModelDescriptor
import com.openbank.agent.domain.model.Sensitivity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class CreditOfficerServiceTest {
    private val mapper = jacksonObjectMapper()
    private val id = UUID.randomUUID()
    private val dossier = mapper.readTree(
        """{"schemaVersion":1,"applicationId":"$id","facts":[{"pointer":"/application/status","label":"State","value":"ASSESSMENT"}],"openItems":[],"policy":{"outcome":"REFER","reasons":[],"matchedRuleIds":[],"policyVersions":{},"inputSnapshotHash":null}}""",
    )
    private val reply = """
        {"summary":"Human review required.","facts":[{"text":"Application is in assessment.","pointer":"/application/status","value":"ASSESSMENT"}],"openItems":[],"memo":"Check the evidence.","customerExplanation":"We need to review your evidence."}
    """.trimIndent()

    private fun gateway(): ModelGateway = mockk {
        every { availableModels() } returns listOf(
            ModelDescriptor("gpt", "openai-compat", "http://litellm.ai-platform.svc:4000/v1", Sensitivity.HOSTED),
        )
        every { defaultModelId() } returns "gpt"
    }

    @Test
    fun `generates one zero tool brief with exact dossier provenance`(): Unit = runBlocking {
        val lending = mockk<LendingOfficerReadPort> {
            every { dossier(id) } returns
                this@CreditOfficerServiceTest.dossier
        }
        val chat = mockk<AgentChatService>()
        coEvery { chat.run(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            AgentChatService.ChatOutcome(reply = reply, model = "gpt", toolCalls = emptyList())
        val repository = mockk<CreditOfficerBriefRepository> { every { insert(any()) } returns Unit }
        val service =
            CreditOfficerService(lending, chat, repository, mapper, gateway(), CreditOfficerBriefValidator(mapper))
        service.allowHostedModels = true

        val result = service.generate(id, null, "officer@example.test")

        assertThat(result.brief["policy"]["outcome"].asText()).isEqualTo("REFER")
        assertThat(result.modelId).isEqualTo("gpt")
        assertThat(result.actor).isEqualTo("officer@example.test")
        assertThat(result.promptVersion).isEqualTo("credit-officer.v1")
        verify(exactly = 1) { repository.insert(match { it.id == result.id && it.dossierHash.length == 64 }) }
        coVerify(exactly = 1) {
            chat.run(
                any(),
                eq(RegisteredPromptTemplates.creditOfficerPrompt()),
                match {
                    it.single().content.contains("DOSSIER_BEGIN")
                },
                eq("gpt"),
                eq("credit_officer"),
                eq(emptySet()),
                eq(false),
                eq(false),
            )
        }
    }

    @Test
    fun `unavailable model persists nothing`(): Unit = runBlocking {
        val chat = mockk<AgentChatService>()
        coEvery { chat.run(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            AgentChatService.ChatOutcome(
                reply = "unavailable",
                model = "gpt",
                toolCalls = emptyList(),
                unavailable = true,
            )
        val repository = mockk<CreditOfficerBriefRepository>()
        val service = CreditOfficerService(
            mockk { every { dossier(id) } returns this@CreditOfficerServiceTest.dossier },
            chat,
            repository,
            mapper,
            gateway(),
            CreditOfficerBriefValidator(mapper),
        ).also { it.allowHostedModels = true }

        assertThatThrownBy {
            runBlocking { service.generate(id, null, "officer") }
        }.isInstanceOf(CreditOfficerService.ModelUnavailableException::class.java)
        verify(exactly = 0) { repository.insert(any()) }
    }

    @Test
    fun `brief read reauthorizes the exact application before returning evidence`(): Unit = runBlocking {
        val record = CreditOfficerBrief(
            id = UUID.randomUUID(),
            applicationId = id,
            brief = mapper.readTree(reply),
            dossierHash = "hash",
            modelId = "gpt",
            promptVersion = "credit-officer.v1",
            actor = "officer",
            createdAt = Instant.EPOCH,
        )
        val repository = mockk<CreditOfficerBriefRepository> { every { findById(record.id) } returns record }
        val lending = mockk<LendingOfficerReadPort> {
            every { dossier(id) } throws SecurityException("application access denied")
        }
        val service = CreditOfficerService(
            lending,
            mockk(),
            repository,
            mapper,
            gateway(),
            CreditOfficerBriefValidator(mapper),
        )

        assertThatThrownBy { runBlocking { service.get(record.id) } }
            .isInstanceOf(SecurityException::class.java)
            .hasMessage("application access denied")
        verify(exactly = 1) { lending.dossier(id) }
    }

    @Test
    fun `latest brief reauthorizes the requested application`(): Unit = runBlocking {
        val repository = mockk<CreditOfficerBriefRepository>()
        val lending = mockk<LendingOfficerReadPort> {
            every { dossier(id) } throws SecurityException("application access denied")
        }
        val service = CreditOfficerService(
            lending,
            mockk(),
            repository,
            mapper,
            gateway(),
            CreditOfficerBriefValidator(mapper),
        )

        assertThatThrownBy { runBlocking { service.latest(id) } }
            .isInstanceOf(SecurityException::class.java)
        verify(exactly = 0) { repository.findLatestByApplicationId(any()) }
    }

    @Test
    fun `feedback reauthorizes the application before appending an audit record`(): Unit = runBlocking {
        val briefId = UUID.randomUUID()
        val repository = mockk<CreditOfficerBriefRepository> {
            every { findById(briefId) } returns CreditOfficerBrief(
                id = briefId,
                applicationId = id,
                brief = mapper.readTree(reply),
                dossierHash = "hash",
                modelId = "gpt",
                promptVersion = "credit-officer.v1",
                actor = "officer",
                createdAt = Instant.EPOCH,
            )
        }
        val lending = mockk<LendingOfficerReadPort> {
            every { dossier(id) } throws SecurityException("application access denied")
        }
        val service = CreditOfficerService(
            lending,
            mockk(),
            repository,
            mapper,
            gateway(),
            CreditOfficerBriefValidator(mapper),
        )

        assertThatThrownBy { runBlocking { service.feedback(briefId, "ACCEPT", null, "reviewer") } }
            .isInstanceOf(SecurityException::class.java)
        verify(exactly = 0) { repository.recordFeedback(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `feedback never changes original brief`(): Unit = runBlocking {
        val record = CreditOfficerBrief(
            id = UUID.randomUUID(),
            applicationId = id,
            brief = mapper.readTree(reply),
            dossierHash = "hash",
            modelId = "gpt",
            promptVersion = "credit-officer.v1",
            actor = "officer",
            createdAt = Instant.EPOCH,
        )
        val repository = mockk<CreditOfficerBriefRepository> {
            every { findById(record.id) } returns record
            every { recordFeedback(any(), any(), any(), any(), any(), any()) } answers {
                val feedback = record.copy(
                    feedback = secondArg(),
                    editedMemo = thirdArg(),
                    editDistance = arg(3),
                    feedbackActor = arg(4),
                    feedbackAt = lastArg(),
                )
                every { findById(record.id) } returns feedback
                true
            }
        }
        val service = CreditOfficerService(
            mockk { every { dossier(id) } returns this@CreditOfficerServiceTest.dossier },
            mockk(),
            repository,
            mapper,
            gateway(),
            CreditOfficerBriefValidator(mapper),
        )

        val result = service.feedback(record.id, "EDIT", "  A corrected memo.  ", "reviewer")

        assertThat(result?.feedback?.name).isEqualTo("EDIT")
        assertThat(result?.editedMemo).isEqualTo("A corrected memo.")
        assertThat(result?.editDistance).isGreaterThan(0)
        assertThat(result?.brief).isEqualTo(record.brief)
    }
}
