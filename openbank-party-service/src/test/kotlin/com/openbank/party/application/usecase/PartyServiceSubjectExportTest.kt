// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class PartyServiceSubjectExportTest {

    @Test
    fun `the subject's export never asks for the KYC case`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val now = Clock.systemUTC().instant()
        val party = Party(
            id = id, partyType = PartyType.INDIVIDUAL, status = PartyStatus.ACTIVE,
            legalName = "Test subject", tradingName = null, dateOfBirth = null, nationality = null,
            taxId = null, registrationNumber = null, email = "test@example.test", phone = null, address = null,
            kycStatus = KycStatus.APPROVED, createdAt = now, updatedAt = now,
        )
        val service = PartyService().apply {
            partyRepo = mockk {
                coEvery { findById(id) } returns party
                coEvery { revealTaxId(id) } returns "synthetic-id"
            }
            documentRepo = mockk { coEvery { findByPartyId(id) } returns emptyList() }
            amlProfileRepo = mockk { coEvery { findCurrent(id) } returns null }
            gdprAggregation = mockk { coEvery { fetchCardData(id) } returns listOf(mapOf("id" to "card-1")) }
            clock = Clock.systemUTC()
        }

        val export = service.exportSubjectData(id)

        assertThat(export.party).isEqualTo(party.copy(taxId = "synthetic-id"))
        assertThat(export.cards).hasSize(1)
        coVerify(exactly = 0) { service.gdprAggregation.fetchKycData(any()) }
    }
}
