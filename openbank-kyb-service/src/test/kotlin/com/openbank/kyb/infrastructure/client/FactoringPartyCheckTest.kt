// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.infrastructure.client

import io.mockk.coEvery
import io.mockk.mockk
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class FactoringPartyCheckTest {
    private val partyId = UUID.randomUUID()
    private val client = mockk<PartyServiceRestClient>()
    private val gateway = PartyServiceGateway().also { it.client = client }
    private val entity = PartyRecord(
        legalName = "Synthetic entity",
        kycStatus = "APPROVED",
        status = "ACTIVE",
        address = null,
        id = partyId,
        partyType = "COMPANY",
        registrationCountry = "CZ",
        registrationNumber = "00000001",
    )

    @Test
    fun `binds party, country, exact number, status and legal type on the trusted read`(): Unit = runBlocking {
        coEvery { client.getParty(partyId) } returns entity
        assertThat(gateway.matchesActiveEntity(partyId, "00000001", false)).isTrue()
        assertThat(gateway.matchesActiveEntity(partyId, "00000001", true)).isFalse()
        coEvery { client.getParty(partyId) } returns entity.copy(partyType = "SOLE_TRADER")
        assertThat(gateway.matchesActiveEntity(partyId, "00000001", true)).isTrue()
        for (invalid in listOf(
            entity.copy(id = UUID.randomUUID()),
            entity.copy(status = "SUSPENDED"),
            entity.copy(mergedIntoPartyId = UUID.randomUUID()),
            entity.copy(kycStatus = null),
            entity.copy(partyType = "INDIVIDUAL"),
            entity.copy(registrationCountry = "SK"),
            entity.copy(registrationNumber = null),
            entity.copy(registrationNumber = "1"),
        )) {
            coEvery { client.getParty(partyId) } returns invalid
            assertThat(gateway.matchesActiveEntity(partyId, "00000001", false)).isFalse()
        }
    }

    @Test
    fun `only a missing party is negative evidence while an outage propagates`(): Unit = runBlocking {
        coEvery { client.getParty(partyId) } throws NotFoundException()
        assertThat(gateway.matchesActiveEntity(partyId, "00000001", false)).isFalse()
        coEvery { client.getParty(partyId) } throws ServiceUnavailableException()
        assertThatThrownBy { runBlocking { gateway.matchesActiveEntity(partyId, "00000001", false) } }
            .isInstanceOf(ServiceUnavailableException::class.java)
    }
}
