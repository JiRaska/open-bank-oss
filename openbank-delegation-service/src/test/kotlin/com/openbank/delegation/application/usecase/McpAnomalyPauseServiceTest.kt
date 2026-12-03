// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.McpGrantPausePort
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.McpAnomalyPattern
import com.openbank.delegation.domain.model.McpAnomalyPausePolicy
import com.openbank.delegation.domain.model.McpAnomalySignals
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.runtime.Startup
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class McpAnomalyPauseServiceTest {

    private val grantId = UUID.randomUUID()
    private val lifecycle = mockk<McpGrantPausePort>()
    private val connection = UUID.randomUUID()
    private val registry = SimpleMeterRegistry()
    private val burst =
        McpAnomalySignals(newPayeeProposalsLast24h = 3, proposalsByGrantLastHour = 10)

    private fun count(decision: String) =
        registry.find("openbank.delegation.mcp.anomaly.pause").tag("decision", decision).counters().sumOf { it.count() }

    @Test
    fun `SHADOW (default) - nothing is paused and would-pause is recorded`() = runBlocking<Unit> {
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.SHADOW)
            .evaluate(grantId, connection, DelegationGranteeType.MCP_CLIENT, DelegationStatus.ACTIVE, burst)
        assertThat(outcome).isEqualTo(McpPauseOutcome.WOULD_PAUSE)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
        // one count per firing pattern: PROPOSAL_BURST + NEW_PAYEE_PROPOSAL_BURST
        assertThat(count("would_pause")).isEqualTo(2.0)
        assertThat(count("paused")).isZero()
    }

    @Test
    fun `ENFORCE - the connection is paused with a precise auto-pause reason`() = runBlocking<Unit> {
        coEvery { lifecycle.pause(any(), any(), any()) } returns 2
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE)
            .evaluate(grantId, connection, DelegationGranteeType.MCP_CLIENT, DelegationStatus.ACTIVE, burst)
        assertThat(outcome).isEqualTo(McpPauseOutcome.PAUSED)
        coVerify(exactly = 1) {
            lifecycle.pause(grantId, connection, "mcp-anomaly-auto-pause:NEW_PAYEE_PROPOSAL_BURST+PROPOSAL_BURST")
        }
        // one count per firing pattern: PROPOSAL_BURST + NEW_PAYEE_PROPOSAL_BURST
        assertThat(count("paused")).isEqualTo(2.0)
    }

    @Test
    fun `ENFORCE with only weak signals pauses nothing`() = runBlocking<Unit> {
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE).evaluate(
            grantId,
            connection,
            DelegationGranteeType.MCP_CLIENT,
            DelegationStatus.ACTIVE,
            McpAnomalySignals(newPayeeProposalsLast24h = 1, proposalsByGrantLastHour = 2),
        )
        assertThat(outcome).isEqualTo(McpPauseOutcome.NONE)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
    }

    // The pause inputs are exactly this allow-list: adding any field (a fraud verdict or reason
    // code included) fails here and forces a review of whether it may feed a pause.
    @Test
    fun `the pause signal type has exactly the allow-listed inputs`() {
        val fields = McpAnomalySignals::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }
            .toSet()
        assertThat(fields).isEqualTo(
            setOf(
                "proposalsByGrantLastHour",
                "distinctKeysForClientLast24h",
                "newPayeeProposalsLast24h",
                "readScrapingSuspected",
            ),
        )
    }

    @Test
    fun `a new-payee burst alone never pauses, even in ENFORCE`() = runBlocking<Unit> {
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE).evaluate(
            grantId,
            connection,
            DelegationGranteeType.MCP_CLIENT,
            DelegationStatus.ACTIVE,
            McpAnomalySignals(newPayeeProposalsLast24h = 5),
        )
        assertThat(outcome).isEqualTo(McpPauseOutcome.NONE)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
    }

    // Review fix 2 (delta): a connection-less grant could not be resumed, so it is never paused.
    @Test
    fun `a grant without a connection is skipped and recorded, never paused`() = runBlocking<Unit> {
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE)
            .evaluate(grantId, null, DelegationGranteeType.MCP_CLIENT, DelegationStatus.ACTIVE, burst)
        assertThat(outcome).isEqualTo(McpPauseOutcome.SKIPPED_NO_CONNECTION)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
        assertThat(count("skipped_no_connection")).isEqualTo(2.0)
    }

    @Test
    fun `new-payee burst counts only with an independent channel signal`() = runBlocking<Unit> {
        val svc = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE)
        val alone = svc.evaluate(
            grantId,
            connection,
            DelegationGranteeType.MCP_CLIENT,
            DelegationStatus.ACTIVE,
            McpAnomalySignals(newPayeeProposalsLast24h = 3, proposalsByGrantLastHour = 9),
        )
        assertThat(alone).isEqualTo(McpPauseOutcome.NONE)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
        assertThat(
            McpAnomalyPausePolicy.patterns(
                McpAnomalySignals(newPayeeProposalsLast24h = 3, distinctKeysForClientLast24h = 3),
            ),
        ).contains(McpAnomalyPattern.NEW_PAYEE_PROPOSAL_BURST, McpAnomalyPattern.KEY_CHURN)
    }

    @Test
    fun `an unknown mode refuses to construct the bean, so the service does not boot`() {
        listOf("enforce", "ENFORCED", "", "ON").forEach { raw ->
            assertThatThrownBy { McpAnomalyPauseMode.parse(raw) }
                .`as`(raw)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("mcp-anomaly-pause.mode")
        }
        assertThat(McpAnomalyPauseMode.parse("SHADOW")).isEqualTo(McpAnomalyPauseMode.SHADOW)
        val startup = McpAnomalyPauseService::class.java.isAnnotationPresent(Startup::class.java)
        assertThat(startup).`as`("validated at boot, not on first use").isTrue()
    }

    @Test
    fun `OFF evaluates nothing`() = runBlocking<Unit> {
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.OFF)
            .evaluate(grantId, connection, DelegationGranteeType.MCP_CLIENT, DelegationStatus.ACTIVE, burst)
        assertThat(outcome).isEqualTo(McpPauseOutcome.NOT_APPLICABLE)
        assertThat(count("would_pause")).isZero()
    }

    @Test
    fun `a pause failure never escapes`() = runBlocking<Unit> {
        coEvery { lifecycle.pause(any(), any(), any()) } throws IllegalStateException("db down")
        val outcome = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE)
            .evaluate(grantId, connection, DelegationGranteeType.MCP_CLIENT, DelegationStatus.ACTIVE, burst)
        assertThat(outcome).isEqualTo(McpPauseOutcome.FAILED)
        // one count per firing pattern: PROPOSAL_BURST + NEW_PAYEE_PROPOSAL_BURST
        assertThat(count("pause_failed")).isEqualTo(2.0)
    }

    @Test
    fun `only ACTIVE MCP_CLIENT grants are eligible`() = runBlocking<Unit> {
        val svc = McpAnomalyPauseService(lifecycle, registry, McpAnomalyPauseMode.ENFORCE)
        assertThat(svc.evaluate(grantId, connection, DelegationGranteeType.PARTY, DelegationStatus.ACTIVE, burst))
            .isEqualTo(McpPauseOutcome.NOT_APPLICABLE)
        assertThat(
            svc.evaluate(grantId, connection, DelegationGranteeType.MCP_CLIENT, DelegationStatus.SUSPENDED, burst),
        )
            .isEqualTo(McpPauseOutcome.NOT_APPLICABLE)
        coVerify(exactly = 0) { lifecycle.pause(any(), any(), any()) }
    }

    @Test
    fun `policy thresholds - each high-confidence pattern fires alone, weak signals never do`() {
        val p = McpAnomalyPausePolicy
        assertThat(p.patterns(McpAnomalySignals(newPayeeProposalsLast24h = 3))).isEmpty()
        assertThat(
            p.patterns(McpAnomalySignals(proposalsByGrantLastHour = 10)),
        ).containsExactly(McpAnomalyPattern.PROPOSAL_BURST)
        assertThat(p.patterns(McpAnomalySignals(proposalsByGrantLastHour = 9))).isEmpty()
        assertThat(
            p.patterns(McpAnomalySignals(distinctKeysForClientLast24h = 3)),
        ).containsExactly(McpAnomalyPattern.KEY_CHURN)
        assertThat(p.patterns(McpAnomalySignals(distinctKeysForClientLast24h = 2))).isEmpty()
        assertThat(
            p.patterns(McpAnomalySignals(readScrapingSuspected = true)),
        ).containsExactly(McpAnomalyPattern.READ_SCRAPING)
        assertThat(p.isAutoPause(p.reasonFor(setOf(McpAnomalyPattern.KEY_CHURN)))).isTrue()
        assertThat(p.isAutoPause("fraud/AML signal")).isFalse()
    }
}
