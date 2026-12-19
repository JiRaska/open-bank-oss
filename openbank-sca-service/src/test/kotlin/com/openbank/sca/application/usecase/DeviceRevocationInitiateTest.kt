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

/** What a DEVICE_REVOCATION challenge must name before one exists (#19204). */
class DeviceRevocationInitiateTest {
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
    private val device = UUID.randomUUID()

    @Test
    fun `a challenge without a device, or with anything else beside it, is refused`() {
        listOf(
            null,
            linking(null),
            linking(device).copy(amount = "1.00"),
            linking(device).copy(cardId = "card"),
            linking(device).copy(approvalRequestId = "request"),
            linking(device).copy(reference = "note"),
        ).forEach {
            assertThatThrownBy { initiate(ScaPurpose.DEVICE_REVOCATION, it) }.`as`(it.toString())
                .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("deviceId")
        }
        assertThat(challenges).isEmpty()
    }

    @Test
    fun `no other purpose may name a device its signature would not cover`() {
        listOf(ScaPurpose.LOGIN, ScaPurpose.CARD_MANAGEMENT, ScaPurpose.PAYMENT_INITIATION).forEach {
            assertThatThrownBy { initiate(it, linking(device)) }.`as`(it.name)
                .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("DEVICE_REVOCATION")
        }
        assertThat(challenges).isEmpty()
    }

    @Test
    fun `two devices get two challenges and a double submit gets one`() {
        val first = initiate(ScaPurpose.DEVICE_REVOCATION, linking(device))
        assertThat(initiate(ScaPurpose.DEVICE_REVOCATION, linking(UUID.randomUUID())).id).isNotEqualTo(first.id)
        assertThat(initiate(ScaPurpose.DEVICE_REVOCATION, linking(device)).id).isEqualTo(first.id)
    }

    private fun linking(deviceId: UUID?) = DynamicLinkingData(null, null, null, null, null, deviceId = deviceId)

    private fun initiate(purpose: ScaPurpose, linking: DynamicLinkingData?): ScaChallenge = runBlocking {
        service.initiate(InitiateScaCommand(party, purpose, null, linking, null))
    }
}
