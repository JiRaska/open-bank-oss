// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.openbank.delegation.application.port.out.ScaVerdict
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** Which of the initiator's own challenges count as the first signature of a held payment (#15759). */
class InitiatorScaPurposeTest {
    private val initiator = UUID.randomUUID()
    private val client = mockk<ApprovalScaRestClient>()

    private fun verdict(
        purpose: String?,
        party: UUID = initiator,
        status: String = "COMPLETED",
        consumedAt: String? = "2026-12-24T08:00:00Z",
    ): ScaVerdict = runBlocking {
        val id = UUID.randomUUID()
        coEvery { client.getChallenge(id) } returns ApprovalScaChallengeResponse(id, party, purpose, status, consumedAt)
        RestApprovalScaVerifier(client).verifyConsumedInitiatorChallenge(id, initiator)
    }

    @Test
    fun `a payment challenge and one that binds the payee verification both count`() {
        assertThat(verdict("PAYMENT_INITIATION")).isEqualTo(ScaVerdict.VERIFIED)
        assertThat(verdict("APPROVAL")).isEqualTo(ScaVerdict.VERIFIED)
    }

    @Test
    fun `any other purpose, person or state is refused`() {
        assertThat(verdict("LOGIN")).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict(null)).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", party = UUID.randomUUID())).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", status = "PENDING")).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", consumedAt = null)).isEqualTo(ScaVerdict.REFUSED)
    }
}
