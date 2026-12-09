// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.fincrime.FraudVerdict
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ProposalFraudEvidenceTest {

    private fun assessed() = ProposalFraudEvidence.Assessed(
        verdict = FraudVerdict.ALLOW,
        ruleVersion = "v4",
        shadowVerdict = FraudVerdict.CHALLENGE,
        shadowScore = 40,
        shadowReasons = listOf("NEW_PAYEE", "PROPOSAL_BURST"),
        shadowModelVersion = "mcp-channel-rules-v1",
    )

    @Test
    fun `assessed evidence keeps common and shadow verdicts separate`() {
        val evidence = assessed()

        assertThat(evidence.verdict).isEqualTo(FraudVerdict.ALLOW)
        assertThat(evidence.shadowVerdict).isEqualTo(FraudVerdict.CHALLENGE)
        assertThat(evidence.toString()).doesNotContain("IBAN").doesNotContain("amount")
    }

    @Test
    fun `evidence refuses unknown verdicts and unbounded text or reasons`() {
        assertThatThrownBy { assessed().copy(verdict = FraudVerdict.UNKNOWN) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(shadowVerdict = FraudVerdict.UNKNOWN) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(ruleVersion = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(ruleVersion = "v".repeat(65)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(shadowModelVersion = "m".repeat(65)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(shadowReasons = listOf("raw payee name")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { assessed().copy(shadowScore = 101) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `unavailable has a bounded cause and no fabricated verdict`() {
        val evidence = ProposalFraudEvidence.Unavailable(
            ProposalFraudEvidence.UnavailableCause.TIMEOUT,
        )

        assertThat(evidence.cause).isEqualTo(ProposalFraudEvidence.UnavailableCause.TIMEOUT)
    }
}
