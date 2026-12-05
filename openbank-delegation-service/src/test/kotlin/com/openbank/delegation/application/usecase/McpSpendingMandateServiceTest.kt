// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.BusinessSigningRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.GrantValidityRepository
import com.openbank.delegation.application.port.out.McpSpendingMandateConflictException
import com.openbank.delegation.application.port.out.McpSpendingMandateRepository
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.delegation.domain.model.MandateWideningRequiresScaException
import com.openbank.delegation.domain.model.McpSpendingMandate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** ADR-0400 D4 — the edit path when the trusted-payee lookup fails: SCA required, nothing written. */
class McpSpendingMandateServiceTest {
    private val now = OffsetDateTime.of(2026, 12, 2, 10, 0, 0, 0, ZoneOffset.UTC)
    private val party = UUID.randomUUID()
    private val client = "mcp-hosted-reference"
    private val grant = DelegationGrant(
        grantorPartyId = party,
        granteePartyId = DelegationGrant.mcpClientGranteeId(client),
        granteeType = DelegationGranteeType.MCP_CLIENT,
        granteeClientId = client,
        granteeKeyThumbprint = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs",
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = UUID.randomUUID(),
        capabilities = setOf(DelegationCapability.ACCOUNT_PROPOSE_PAYMENT),
        validFrom = now.minusDays(1),
        validTo = now.plusDays(30),
        status = DelegationStatus.ACTIVE,
        createdAt = now.minusDays(1),
        updatedAt = now.minusDays(1),
    )
    private val known = McpSpendingMandate(
        id = UUID.randomUUID(),
        grantId = grant.id,
        currency = "CZK",
        maxPerPayment = BigDecimal("100.00"),
        maxPerPeriod = null,
        period = null,
        payeePolicy = MandatePayeePolicy.KNOWN_PAYEES,
        listedPayeeIbans = emptySet(),
        expiresAt = null,
    )
    private val grants = mockk<DelegationRepository>()
    private val mandates = mockk<McpSpendingMandateRepository>()
    private val sca = mockk<ScaChallengeClient>()
    private val trusted = mockk<BusinessSigningRepository>()
    private val service = McpSpendingMandateService(
        grants,
        mandates,
        sca,
        trusted,
        Clock.fixed(now.toInstant(), ZoneOffset.UTC),
    )

    private val toListed = McpSpendingMandateSpec(
        currency = "CZK",
        maxPerPayment = BigDecimal("100.00"),
        maxPerPeriod = null,
        period = null,
        payeePolicy = MandatePayeePolicy.LISTED_PAYEES,
        listedPayeeIbans = setOf("CZ6508000000192000145399"),
        expiresAt = null,
    )

    @Test
    fun `a failed trusted-payee lookup on KNOWN to LISTED requires SCA and writes nothing`(): Unit = runBlocking {
        coEvery { grants.findById(grant.id) } returns grant
        coEvery { mandates.find(grant.id) } returns known
        coEvery { trusted.listActivePayees(party) } throws IllegalStateException("store down")

        assertThatThrownBy { runBlocking { service.put(party, grant.id, toListed, scaChallengeId = null) } }
            .isInstanceOf(MandateWideningRequiresScaException::class.java)
        coVerify(exactly = 0) { mandates.write(any(), any(), any(), any()) }
        coVerify(exactly = 0) { sca.consumeChallenge(any(), any(), any()) }
    }

    @Test
    fun `a validity shortening that loses its compare-and-set is a 409 conflict`(): Unit = runBlocking {
        val validity = mockk<GrantValidityRepository>()
        service.validity = validity
        coEvery { grants.findById(grant.id) } returns grant
        coEvery { validity.shortenValidity(any(), any(), any()) } returns false

        assertThatThrownBy { runBlocking { service.shortenValidity(party, grant.id, now.plusDays(1)) } }
            .isInstanceOf(McpSpendingMandateConflictException::class.java)
    }

    @Test
    fun `another customer's grant is not found and nothing is written`(): Unit = runBlocking {
        val validity = mockk<GrantValidityRepository>()
        service.validity = validity
        coEvery { grants.findById(grant.id) } returns grant

        assertThatThrownBy { runBlocking { service.shortenValidity(UUID.randomUUID(), grant.id, now.plusDays(1)) } }
            .isInstanceOf(McpMandateGrantNotFoundException::class.java)
        coVerify(exactly = 0) { validity.shortenValidity(any(), any(), any()) }
    }
}
