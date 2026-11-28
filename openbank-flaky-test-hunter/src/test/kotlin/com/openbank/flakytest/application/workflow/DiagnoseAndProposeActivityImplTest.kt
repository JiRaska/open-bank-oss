// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.flakytest.application.workflow

import com.openbank.flakytest.application.port.out.FindingRepository
import com.openbank.flakytest.application.port.out.GitHubProposalPort
import com.openbank.flakytest.application.port.out.LlmDiagnosisPort
import com.openbank.flakytest.domain.model.FindingSeverity
import com.openbank.flakytest.domain.model.FindingStatus
import com.openbank.flakytest.domain.model.FlakyTestCheckType
import com.openbank.flakytest.domain.model.FlakyTestFinding
import com.openbank.flakytest.infrastructure.config.FlakyTestHunterConfig
import com.openbank.flakytest.infrastructure.config.WriterBaseRef
import com.openbank.flakytest.infrastructure.policy.PrPathDecision
import com.openbank.flakytest.infrastructure.policy.PrPathGateVocabulary
import com.openbank.flakytest.infrastructure.policy.PrPathPolicyGate
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional

/**
 * ADR-0031 D9 phase-3 / D5: proves the AI-attributed [AuditEvent] fires for BOTH dispositions this
 * capability can reach — a real GitHub PR, and the ticket-only fallback — not only the success path.
 * Phase 3 adds the policy gate: a Denied decision must veto the GitHub call entirely (verified with
 * a mock port, not assumed), and the audit payload must record the policy-blocked disposition.
 * `runOnVertxContext` is overridden with `runBlocking` (the established fleet pattern, see
 * `openbank-governance-auditor`'s `DetectViolationsActivityImplTest`) since a live Vert.x duplicated
 * context is not available to a plain unit test.
 */
class DiagnoseAndProposeActivityImplTest {

    private val llm = mockk<LlmDiagnosisPort>()
    private val githubProposal = mockk<GitHubProposalPort>()
    private val findingRepository = mockk<FindingRepository>()
    private val auditPublisher = mockk<AuditEventPublisher>(relaxed = true)
    private val prPathGate = mockk<PrPathPolicyGate>()
    private val config = mockk<FlakyTestHunterConfig> {
        every { modelId() } returns "deepseek-ai/DeepSeek-V3.2"
        every { githubApiUrl() } returns "https://api.github.com"
        every { githubRepo() } returns "JiRaska/open-bank-oss"
        every { githubToken() } returns Optional.empty()
        every { llmGatewayUrl() } returns "http://litellm.ai-platform:4000"
        every { repoRoot() } returns "."
        every { writerBaseRef() } returns WriterBaseRef.MAIN
    }

    private val activity = object : DiagnoseAndProposeActivityImpl(
        llm,
        githubProposal,
        findingRepository,
        auditPublisher,
        config,
        prPathGate,
    ) {
        override fun <T> runOnVertxContext(block: suspend () -> T): T = runBlocking { block() }
    }

    private fun aFinding() = FlakyTestFinding(
        id = "finding-1",
        checkType = FlakyTestCheckType.RUNBLOCKING_UNIT_MISSING,
        severity = FindingSeverity.CRITICAL,
        detectedAt = Instant.now(),
        title = "SomeTest.kt:12 uses the unsafe '= runBlocking {' form without ': Unit'",
        component = "openbank-flaky-test-hunter/src/test/kotlin/.../SomeTest.kt",
        filePath = "openbank-flaky-test-hunter/src/test/kotlin/.../SomeTest.kt",
        rawMetricValue = BigDecimal.ONE,
        threshold = BigDecimal.ZERO,
        rootCause = "expression-body runBlocking with no explicit Unit return type",
    )

    @Test
    fun `a real PR opened records an ALLOW policy decision and SUCCESS result`() {
        val finding = aFinding()
        coEvery { llm.proposeFixDiff(finding, finding.rootCause!!) } returns "add-explicit-unit-return-type"
        coEvery { prPathGate.decide(finding) } returns PrPathDecision.Allowed("flaky-test-hunter/unit-return-finding-")
        coEvery {
            githubProposal.openProposalPr(finding, "add-explicit-unit-return-type")
        } returns "https://github.com/JiRaska/open-bank-oss/pull/9001"
        coEvery { findingRepository.update(any()) } answers { firstArg() }

        val before = Instant.now()
        val result = activity.propose(finding)
        val after = Instant.now()

        assertThat(result.proposalUrl).isEqualTo("https://github.com/JiRaska/open-bank-oss/pull/9001")
        val captured = slot<AuditEvent>()
        coVerify(exactly = 1) { auditPublisher.publish(capture(captured)) }
        val event = captured.captured
        assertThat(event.timestamp).isBetween(before, after)
        assertThat(event.actorType).isEqualTo("AI_AGENT")
        assertThat(event.actorId).isEqualTo("flaky-test-hunter")
        assertThat(event.operation).isEqualTo("agent.github.pr_open")
        assertThat(event.resourceType).isEqualTo("flaky_test_finding")
        assertThat(event.resourceId).isEqualTo("finding-1")
        assertThat(event.result).isEqualTo(AuditResult.SUCCESS)
        assertThat(event.payload["policy_decision"]).isEqualTo("ALLOW")
        assertThat(event.payload["policy_blocked"]).isEqualTo(false)
        assertThat(event.payload["policy_denial_reason"]).isNull()
        assertThat(event.payload["tool"]).isEqualTo("gh.pr.open")
        assertThat(event.payload["resource"]).isEqualTo("github-pr")
        assertThat(event.payload["pr_branch"]).isEqualTo("flaky-test-hunter/unit-return-finding-")
        assertThat(event.payload["pr_base_ref"]).isEqualTo("main")
        assertThat(event.payload["model_id"]).isEqualTo("deepseek-ai/DeepSeek-V3.2")
        assertThat(event.payload["proposal_url"]).isEqualTo("https://github.com/JiRaska/open-bank-oss/pull/9001")
        assertThat(event.payload["pr_url"]).isEqualTo("https://github.com/JiRaska/open-bank-oss/pull/9001")
    }

    @Test
    fun `no mechanical fix falls back to the ticket path and records a DENY policy decision`() {
        val finding = aFinding()
        coEvery { llm.proposeFixDiff(finding, finding.rootCause!!) } returns null
        coEvery { githubProposal.openTicket(finding, finding.rootCause!!) } returns
            "https://github.com/JiRaska/open-bank-oss/issues/9001"
        coEvery { findingRepository.update(any()) } answers { firstArg() }

        val result = activity.propose(finding)

        assertThat(result.proposalUrl).isEqualTo("https://github.com/JiRaska/open-bank-oss/issues/9001")
        val captured = slot<AuditEvent>()
        coVerify(exactly = 1) { auditPublisher.publish(capture(captured)) }
        val event = captured.captured
        assertThat(event.operation).isEqualTo("flaky-test-hunter.github.ticket_opened")
        assertThat(event.result).isEqualTo(AuditResult.SUCCESS)
        assertThat(event.payload["policy_decision"]).isEqualTo("DENY")
        assertThat(event.payload["policy_blocked"]).isEqualTo(false)
        assertThat(event.payload["tool"]).isNull()
        assertThat(event.payload["proposal_url"]).isEqualTo(
            "https://github.com/JiRaska/open-bank-oss/issues/9001",
        )
        assertThat(event.payload["pr_url"]).isNull()
        // No PR path was considered at all — the gate is never consulted.
        coVerify { prPathGate wasNot Called }
        coVerify(exactly = 0) { githubProposal.openProposalPr(any(), any()) }
    }

    @Test
    fun `a fix diff exists but the GitHub write is refused still records DENY, never a fabricated ALLOW`() {
        val finding = aFinding()
        coEvery { llm.proposeFixDiff(finding, finding.rootCause!!) } returns "add-explicit-unit-return-type"
        coEvery { prPathGate.decide(finding) } returns PrPathDecision.Allowed("flaky-test-hunter/unit-return-finding-")
        // Fail-closed adapter refusal (no token, ineligible finding, or a failed GitHub call) — null,
        // never an exception and never a fabricated URL.
        coEvery { githubProposal.openProposalPr(finding, "add-explicit-unit-return-type") } returns null
        coEvery { githubProposal.openTicket(finding, finding.rootCause!!) } returns
            "https://github.com/JiRaska/open-bank-oss/issues/9002"
        coEvery { findingRepository.update(any()) } answers { firstArg() }

        activity.propose(finding)

        val captured = slot<AuditEvent>()
        coVerify(exactly = 1) { auditPublisher.publish(capture(captured)) }
        val event = captured.captured
        assertThat(event.operation).isEqualTo("agent.github.pr_open")
        assertThat(event.payload["policy_decision"]).isEqualTo("DENY")
        assertThat(event.payload["policy_blocked"]).isEqualTo(false)
        assertThat(event.result).isEqualTo(AuditResult.DENIED)
        assertThat(event.payload["proposal_url"]).isEqualTo(
            "https://github.com/JiRaska/open-bank-oss/issues/9002",
        )
        assertThat(event.payload["pr_url"]).isNull()
    }

    @Test
    fun `a policy gate denial vetoes the entire PR path and records the policy-blocked disposition`() {
        assertPolicyBlocked(PrPathGateVocabulary.REASON_PDP_UNREACHABLE)
    }

    @Test
    fun `a disabled PR writer makes no GitHub write and audits the policy-blocked disposition`() {
        assertPolicyBlocked(PrPathGateVocabulary.REASON_POLICY_GATE_DISABLED)
    }

    private fun assertPolicyBlocked(reason: String) {
        val finding = aFinding()
        coEvery { llm.proposeFixDiff(finding, finding.rootCause!!) } returns "add-explicit-unit-return-type"
        coEvery { prPathGate.decide(finding) } returns
            PrPathDecision.Denied(reason)
        coEvery { githubProposal.openTicket(finding, finding.rootCause!!) } returns
            "https://github.com/JiRaska/open-bank-oss/issues/9003"
        coEvery { findingRepository.update(any()) } answers { firstArg() }

        val result = activity.propose(finding)

        // The GitHub port is never touched — no branch, no commit, no PR.
        coVerify(exactly = 0) { githubProposal.openProposalPr(any(), any()) }
        // The finding still reaches a human: the ticket fallback runs and it is recorded as proposed.
        coVerify(exactly = 1) { githubProposal.openTicket(finding, finding.rootCause!!) }
        assertThat(result.status).isEqualTo(FindingStatus.PROPOSED)
        val captured = slot<AuditEvent>()
        coVerify(exactly = 1) { auditPublisher.publish(capture(captured)) }
        val event = captured.captured
        assertThat(event.operation).isEqualTo("agent.github.pr_open")
        assertThat(event.result).isEqualTo(AuditResult.DENIED)
        assertThat(event.payload["policy_decision"]).isEqualTo("DENY")
        assertThat(event.payload["policy_blocked"]).isEqualTo(true)
        assertThat(event.payload["policy_denial_reason"]).isEqualTo(reason)
        assertThat(event.payload["tool"]).isEqualTo("gh.pr.open")
        assertThat(event.payload["resource"]).isEqualTo("github-pr")
        assertThat(event.payload["pr_branch"]).isEqualTo("flaky-test-hunter/unit-return-finding-")
        assertThat(event.payload["proposal_url"]).isEqualTo(
            "https://github.com/JiRaska/open-bank-oss/issues/9003",
        )
        assertThat(event.payload["pr_url"]).isNull()
    }
}
