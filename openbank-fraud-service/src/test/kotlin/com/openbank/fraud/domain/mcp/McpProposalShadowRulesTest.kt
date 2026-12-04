// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.domain.mcp

import com.openbank.libs.fincrime.FraudVerdict
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class McpProposalShadowRulesTest {

    private fun signals(
        amount: String = "100",
        newPayee: Boolean? = false,
        connectionAge: Long = 86_400,
        proposalAge: Long = 600,
        keyNovel: Boolean = false,
        burst: Long = 0,
        newPayeeBurst: Long = 0,
    ) = McpProposalSignals(
        BigDecimal(amount),
        "EUR",
        newPayee,
        connectionAge,
        proposalAge,
        keyNovel,
        burst,
        newPayeeBurst,
    )

    @Test
    fun `a known payee on a mature connection is ALLOW with no reasons`() {
        val a = McpProposalShadowRules.assess(signals())
        assertThat(a.verdict).isEqualTo(FraudVerdict.ALLOW)
        assertThat(a.reasons).isEmpty()
        assertThat(a.modelVersion).isEqualTo("mcp-channel-rules-v1")
    }

    @Test
    fun `each rule emits exactly its own reason code`() {
        assertThat(
            McpProposalShadowRules.assess(signals(newPayee = true)).reasons,
        ).containsExactly(McpRiskReason.NEW_PAYEE)
        assertThat(
            McpProposalShadowRules.assess(signals(newPayee = null)).reasons,
        ).containsExactly(McpRiskReason.PAYEE_UNKNOWN)
        assertThat(
            McpProposalShadowRules.assess(signals(amount = "5000")).reasons,
        ).containsExactly(McpRiskReason.AMOUNT_BAND_HIGH)
        assertThat(McpProposalShadowRules.assess(signals(connectionAge = 3_599)).reasons)
            .containsExactly(McpRiskReason.YOUNG_CONNECTION)
        assertThat(
            McpProposalShadowRules.assess(signals(keyNovel = true)).reasons,
        ).containsExactly(McpRiskReason.NOVEL_KEY)
        assertThat(
            McpProposalShadowRules.assess(signals(proposalAge = 9)).reasons,
        ).containsExactly(McpRiskReason.HASTY_APPROVAL)
        assertThat(
            McpProposalShadowRules.assess(signals(burst = 4)).reasons,
        ).containsExactly(McpRiskReason.PROPOSAL_BURST)
    }

    @Test
    fun `boundaries sit exactly on the documented thresholds`() {
        assertThat(McpProposalShadowRules.assess(signals(amount = "4999.99")).reasons).isEmpty()
        assertThat(McpProposalShadowRules.assess(signals(connectionAge = 3_600)).reasons).isEmpty()
        assertThat(McpProposalShadowRules.assess(signals(proposalAge = 10)).reasons).isEmpty()
        assertThat(McpProposalShadowRules.assess(signals(burst = 3)).reasons).isEmpty()
    }

    @Test
    fun `a burst of new-payee proposals on a fresh connection and key reaches DECLINE`() {
        val a = McpProposalShadowRules.assess(
            signals(
                amount = "6000",
                newPayee = true,
                connectionAge = 60,
                keyNovel = true,
                burst = 5,
                newPayeeBurst = 2,
            ),
        )
        assertThat(a.reasons).contains(McpRiskReason.NEW_PAYEE_BURST, McpRiskReason.PROPOSAL_BURST)
        assertThat(a.score).isEqualTo(100)
        assertThat(a.verdict).isEqualTo(FraudVerdict.DECLINE)
    }

    @Test
    fun `verdict bands map score to the existing verdicts and never to UNKNOWN`() {
        assertThat(McpProposalShadowRules.verdictFor(39)).isEqualTo(FraudVerdict.ALLOW)
        assertThat(McpProposalShadowRules.verdictFor(40)).isEqualTo(FraudVerdict.CHALLENGE)
        assertThat(McpProposalShadowRules.verdictFor(60)).isEqualTo(FraudVerdict.REVIEW)
        assertThat(McpProposalShadowRules.verdictFor(85)).isEqualTo(FraudVerdict.DECLINE)
        (0..100).forEach { assertThat(McpProposalShadowRules.verdictFor(it)).isNotEqualTo(FraudVerdict.UNKNOWN) }
    }

    @Test
    fun `reason codes are a closed bounded set`() {
        assertThat(McpRiskReason.entries).hasSize(8)
    }

    @Test
    fun `negative inputs are refused`() {
        assertThatThrownBy { signals(amount = "0") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { signals(connectionAge = -1) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
