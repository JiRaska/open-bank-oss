// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.sca.application.port.`in`.RevocationMode
import com.openbank.sca.application.port.`in`.RevokeDeviceCommand
import com.openbank.sca.application.port.out.EnrolledDeviceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** The use case itself decides who owes a step-up; it does not trust the resource to have asked (#19204). */
class DeviceRevocationStepUpTest {
    private val devices = mockk<EnrolledDeviceRepository> {
        coEvery { revokeWithAudit(any(), any(), any()) } returns true
    }
    private val service = ScaService(
        repository = mockk(),
        otpGenerator = mockk(),
        otpStore = mockk(),
        notificationDispatchGuard = mockk(),
        idempotencyStore = mockk(),
        enrolledDeviceRepository = devices,
        decisionStore = mockk(),
        assertionVerifier = mockk(),
        partyTypeLookup = mockk(),
        objectMapper = ObjectMapper(),
        metrics = mockk(),
        idempotencyTtlSeconds = 300L,
        clock = Clock.systemUTC(),
    )
    private val party = UUID.randomUUID()
    private val device = UUID.randomUUID()

    @Test
    fun `a customer proof without a challenge is refused and no revocation is attempted`() {
        assertThatThrownBy {
            runBlocking {
                service.revoke(RevokeDeviceCommand(party, device, "edge", RevocationMode.CUSTOMER_PROOF, null))
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("DEVICE_REVOCATION")
        confirmVerified(devices)
    }

    @Test
    fun `staff revoke as before and a challenge is never looked at`(): Unit = runBlocking {
        // The challenge repository is a strict mock: reading it would throw.
        service.revoke(RevokeDeviceCommand(party, device, "operator", RevocationMode.STAFF, UUID.randomUUID()))
        coVerify(exactly = 1) { devices.revokeWithAudit(party, device, "operator") }
    }
}
