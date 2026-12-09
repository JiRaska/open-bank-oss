// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.domain.mcp

import com.openbank.fraud.domain.rules.FraudThresholdFixtures
import com.openbank.libs.fincrime.FraudVerdict
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class McpProposalShadowRulesTest {

    private fun signals(
        amount: String = "100.00",
        newPayee: Boolean? = false,
        proposalAgeSeconds: Long = 60,
        previousProposals: Long = 0,
        previousNewPayees: Long = 0,
    ) = McpProposalSignals(
        amount = BigDecimal(amount),
        currency = "EUR",
        newPayee = newPayee,
        proposalAgeSeconds = proposalAgeSeconds,
        previousProposals = previousProposals,
        previousNewPayees = previousNewPayees,
    )

    @Test
    fun `low risk proposal is allowed by the independent shadow model`() {
        val result = McpProposalShadowRules.assess(signals(), FraudThresholdFixtures.SEED_V1)

        assertThat(result.verdict).isEqualTo(FraudVerdict.ALLOW)
        assertThat(result.score).isZero()
        assertThat(result.reasons).isEmpty()
        assertThat(result.modelVersion).isEqualTo("mcp-channel-rules-v1")
    }

    @Test
    fun `amount band uses the active per-currency threshold`() {
        val below = McpProposalShadowRules.assess(signals(amount = "19999.99"), FraudThresholdFixtures.SEED_V1)
        val high = McpProposalShadowRules.assess(signals(amount = "20000.00"), FraudThresholdFixtures.SEED_V1)

        assertThat(below.reasons).doesNotContain(McpRiskReason.AMOUNT_BAND_HIGH)
        assertThat(high.reasons).contains(McpRiskReason.AMOUNT_BAND_HIGH)
        assertThat(high.score).isEqualTo(20)
    }

    @Test
    fun `bounded reasons combine without manufacturing a normal verdict`() {
        val result = McpProposalShadowRules.assess(
            signals(
                amount = "20000.00",
                newPayee = true,
                proposalAgeSeconds = 9,
                previousProposals = 4,
                previousNewPayees = 2,
            ),
            FraudThresholdFixtures.SEED_V1,
        )

        assertThat(result.reasons).containsExactlyInAnyOrder(
            McpRiskReason.NEW_PAYEE,
            McpRiskReason.AMOUNT_BAND_HIGH,
            McpRiskReason.HASTY_APPROVAL,
            McpRiskReason.PROPOSAL_BURST,
            McpRiskReason.NEW_PAYEE_BURST,
        )
        assertThat(result.score).isEqualTo(100)
        assertThat(result.verdict).isEqualTo(FraudVerdict.DECLINE)
    }

    @Test
    fun `unknown payee is visible but has zero weight`() {
        val result = McpProposalShadowRules.assess(signals(newPayee = null), FraudThresholdFixtures.SEED_V1)

        assertThat(result.reasons).containsExactly(McpRiskReason.PAYEE_UNKNOWN)
        assertThat(result.score).isZero()
        assertThat(result.verdict).isEqualTo(FraudVerdict.ALLOW)
    }

    @Test
    fun `hasty approval and proposal bursts use their published boundaries`() {
        val hasty = McpProposalShadowRules.assess(signals(proposalAgeSeconds = 9), FraudThresholdFixtures.SEED_V1)
        val notHasty = McpProposalShadowRules.assess(signals(proposalAgeSeconds = 10), FraudThresholdFixtures.SEED_V1)
        val burst = McpProposalShadowRules.assess(signals(previousProposals = 4), FraudThresholdFixtures.SEED_V1)
        val belowBurst = McpProposalShadowRules.assess(signals(previousProposals = 3), FraudThresholdFixtures.SEED_V1)

        assertThat(hasty.reasons).containsExactly(McpRiskReason.HASTY_APPROVAL)
        assertThat(hasty.score).isEqualTo(10)
        assertThat(notHasty.reasons).doesNotContain(McpRiskReason.HASTY_APPROVAL)
        assertThat(burst.reasons).containsExactly(McpRiskReason.PROPOSAL_BURST)
        assertThat(burst.score).isEqualTo(15)
        assertThat(belowBurst.reasons).doesNotContain(McpRiskReason.PROPOSAL_BURST)
    }

    @Test
    fun `new payee burst counts the current proposal only when its payee is new`() {
        val established = McpProposalShadowRules.assess(
            signals(newPayee = false, previousNewPayees = 2),
            FraudThresholdFixtures.SEED_V1,
        )
        val newPayee = McpProposalShadowRules.assess(
            signals(newPayee = true, previousNewPayees = 2),
            FraudThresholdFixtures.SEED_V1,
        )

        assertThat(established.reasons).doesNotContain(McpRiskReason.NEW_PAYEE_BURST)
        assertThat(newPayee.reasons).contains(McpRiskReason.NEW_PAYEE, McpRiskReason.NEW_PAYEE_BURST)
        assertThat(newPayee.score).isEqualTo(55)
    }

    @Test
    fun `verdict thresholds remain the published fraud vocabulary`() {
        assertThat(McpProposalShadowRules.verdictFor(39)).isEqualTo(FraudVerdict.ALLOW)
        assertThat(McpProposalShadowRules.verdictFor(40)).isEqualTo(FraudVerdict.CHALLENGE)
        assertThat(McpProposalShadowRules.verdictFor(60)).isEqualTo(FraudVerdict.REVIEW)
        assertThat(McpProposalShadowRules.verdictFor(85)).isEqualTo(FraudVerdict.DECLINE)
    }
}
