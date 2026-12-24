// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.sca.application.port.`in`.InitiateScaCommand
import com.openbank.sca.application.port.out.ScaChallengeRepository
import com.openbank.sca.application.port.out.ScaDecisionStore
import com.openbank.sca.application.port.out.ScaIdempotencyStore
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaPurpose
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** An amount is bounded before anything is computed with it or stored. */
class ChallengeAmountBoundsTest {
    private val challenges = mutableMapOf<UUID, ScaChallenge>()
    private val keys = mutableMapOf<String, UUID>()
    private val service = ScaService(
        repository = mockk<ScaChallengeRepository> {
            coEvery { save(any()) } answers { firstArg<ScaChallenge>().also { challenges[it.id] = it } }
            coEvery { findById(any()) } answers { challenges[firstArg()] }
        },
        otpGenerator = mockk(),
        otpStore = mockk(),
        notificationDispatchGuard = mockk(relaxed = true),
        idempotencyStore = mockk<ScaIdempotencyStore> {
            coEvery { this@mockk.get(any()) } answers { keys[firstArg()]?.toString() }
            coEvery { save(any(), any(), any()) } answers { keys[firstArg()] = secondArg() }
        },
        enrolledDeviceRepository = mockk(),
        decisionStore = mockk<ScaDecisionStore> { coEvery { find(any()) } returns null },
        assertionVerifier = mockk(),
        partyTypeLookup = mockk(),
        objectMapper = ObjectMapper(),
        metrics = mockk(relaxed = true),
        idempotencyTtlSeconds = 300L,
        clock = Clock.systemUTC(),
    )
    private val party = UUID.randomUUID()
    private val sha = "a".repeat(64)

    @Test
    fun `an amount outside the accepted bounds is refused for an approval`() {
        listOf("1E9999", "1E-9999", "1E+19", "9".repeat(31), "1.005", "abc", "").forEach { amount ->
            refused(
                ScaPurpose.APPROVAL,
                linking(approvalRequestId = "request-1", payloadSha256 = sha)
                    .copy(amount = amount, currency = "CZK", creditorIban = "CZ6508000000192000145399"),
            )
        }
        assertThat(challenges).isEmpty()
    }

    @Test
    fun `an amount longer than any stored one is refused for every purpose`() {
        refused(ScaPurpose.PAYMENT_INITIATION, linking().copy(amount = "1".repeat(31), currency = "CZK"))
        initiate(ScaPurpose.PAYMENT_INITIATION, linking().copy(amount = "1".repeat(30), currency = "CZK"))
    }

    private fun refused(purpose: ScaPurpose, linking: DynamicLinkingData) {
        assertThatThrownBy { initiate(purpose, linking) }.`as`("$purpose $linking")
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun linking(approvalRequestId: String? = null, payloadSha256: String? = null) =
        DynamicLinkingData(
            null,
            null,
            null,
            null,
            null,
            approvalRequestId = approvalRequestId,
            payloadSha256 = payloadSha256,
        )

    private fun initiate(purpose: ScaPurpose, linking: DynamicLinkingData): ScaChallenge = runBlocking {
        service.initiate(InitiateScaCommand(party, purpose, null, linking, null))
    }
}
