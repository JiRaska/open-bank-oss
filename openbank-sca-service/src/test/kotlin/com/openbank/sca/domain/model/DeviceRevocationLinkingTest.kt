// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/** The bytes a device signs to approve a revocation, as literals the app must reproduce (#19204). */
class DeviceRevocationLinkingTest {
    private val now = OffsetDateTime.parse("2026-12-18T10:00:00Z")
    private val device = UUID.fromString("7C9E6679-7425-40DE-944B-E07FC1F90AE7")
    private val party = UUID.randomUUID()
    private val challenge = ScaChallenge(
        id = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"),
        partyId = party,
        purpose = ScaPurpose.DEVICE_REVOCATION,
        method = ScaMethod.PUSH_NOTIFICATION,
        status = ScaStatus.COMPLETED,
        expiresAt = now.plusMinutes(5),
        dynamicLinkingData = DynamicLinkingData(null, null, null, null, null, deviceId = device),
        createdAt = now,
        decidedByPartyId = party,
        decidedByCredentialId = "credential",
    )

    private fun bytes(challenge: ScaChallenge, decision: DeviceDecisionType = DeviceDecisionType.APPROVED) =
        String(challenge.dynamicLinkingPayload(decision), Charsets.UTF_8)

    @Test
    fun `the device signs the purpose and the lower-case id of the device being revoked`() {
        assertThat(bytes(challenge)).isEqualTo(
            "0f8fad5b-d9cb-469f-a165-70867728950e|APPROVED|DEVICE_REVOCATION|7c9e6679-7425-40de-944b-e07fc1f90ae7",
        )
        assertThat(bytes(challenge, DeviceDecisionType.DENIED)).isEqualTo(
            "0f8fad5b-d9cb-469f-a165-70867728950e|DENIED|DEVICE_REVOCATION|7c9e6679-7425-40de-944b-e07fc1f90ae7",
        )
    }

    @Test
    fun `existing purposes keep the bytes they signed before`() {
        val login = challenge.copy(purpose = ScaPurpose.LOGIN, dynamicLinkingData = null)
        assertThat(bytes(login)).isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e|APPROVED||||")
        val card = challenge.copy(
            purpose = ScaPurpose.CARD_MANAGEMENT,
            dynamicLinkingData = DynamicLinkingData(null, null, null, null, null, cardId = "c1", cardAction = "CANCEL"),
        )
        assertThat(bytes(card)).isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e|APPROVED|||||c1|CANCEL")
    }

    @Test
    fun `expiry is inclusive and every other binding is exact`() {
        fun refusal(c: ScaChallenge = challenge, at: OffsetDateTime = now) =
            c.deviceRevocationRefusal(party, device, at)

        assertThat(refusal()).isNull()
        assertThat(refusal(at = challenge.expiresAt)).isEqualTo(DeviceRevocationRefusal.EXPIRED)
        assertThat(refusal(challenge.copy(consumedAt = now))).isEqualTo(DeviceRevocationRefusal.CONSUMED)
        assertThat(refusal(challenge.copy(dynamicLinkingData = null))).isEqualTo(DeviceRevocationRefusal.NOT_LINKED)
        assertThat(refusal(challenge.copy(partyId = UUID.randomUUID()))).isEqualTo(DeviceRevocationRefusal.OTHER_PARTY)
        assertThat(refusal(challenge.copy(decidedByPartyId = UUID.randomUUID())))
            .isEqualTo(DeviceRevocationRefusal.NOT_APPROVED)
        ScaStatus.entries.filter { it != ScaStatus.COMPLETED }.forEach {
            assertThat(refusal(challenge.copy(status = it))).`as`(it.name)
                .isEqualTo(DeviceRevocationRefusal.NOT_APPROVED)
        }
    }

    @Test
    fun `no consumer may spend a revocation challenge and no stated operation matches one`() {
        assertThat(ConsumerScope.General.permits(challenge)).isFalse()
        ReservedNamespace.entries.forEach {
            assertThat(ConsumerScope.Reserved(it).permits(challenge)).`as`(it.name).isFalse()
        }
        assertThat(challenge.dynamicLinkingData?.authorises(null, null, null)).isFalse()
    }
}
