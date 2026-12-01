// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationGranteeGuardEvidenceTest {
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000541")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000542")
    private val granteeId = UUID.fromString("00000000-0000-0000-0000-000000000543")
    private val accountId = UUID.fromString("00000000-0000-0000-0000-000000000544")
    private val occurredAt = Instant.parse("2026-11-29T10:30:00Z")
    private val validFrom = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC)
    private val capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES)

    @Test
    fun `offered and activated events refuse a dormant MCP client`() {
        assertAllRefused(
            {
                DelegationOffered(
                    aggregateId = grantId,
                    lifecycleRevision = 1,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    capabilities = capabilities,
                    validFrom = validFrom,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
            {
                DelegationActivated(
                    aggregateId = grantId,
                    lifecycleRevision = 2,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    capabilities = capabilities,
                    validFrom = validFrom,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
        )
    }

    @Test
    fun `declined and revoked events refuse a dormant MCP client`() {
        assertAllRefused(
            {
                DelegationDeclined(
                    aggregateId = grantId,
                    lifecycleRevision = 3,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
            {
                DelegationRevoked(
                    aggregateId = grantId,
                    lifecycleRevision = 4,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    capabilities = capabilities,
                    reason = "owner-revoked",
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
        )
    }

    @Test
    fun `suspended and reinstated events refuse a dormant MCP client`() {
        assertAllRefused(
            {
                DelegationSuspended(
                    aggregateId = grantId,
                    lifecycleRevision = 5,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    capabilities = capabilities,
                    reason = "risk-hold",
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
            {
                DelegationReinstated(
                    aggregateId = grantId,
                    lifecycleRevision = 6,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    capabilities = capabilities,
                    validFrom = validFrom,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
        )
    }

    @Test
    fun `renounced and expired events refuse a dormant MCP client`() {
        assertAllRefused(
            {
                DelegationRenounced(
                    aggregateId = grantId,
                    lifecycleRevision = 7,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
            {
                DelegationExpired(
                    aggregateId = grantId,
                    lifecycleRevision = 8,
                    grantorPartyId = grantorId,
                    granteePartyId = granteeId,
                    resourceType = DelegationResourceType.ACCOUNT,
                    resourceId = accountId,
                    occurredAt = occurredAt,
                    granteeType = DelegationGranteeType.MCP_CLIENT,
                    granteeClientId = "customer-mcp",
                )
            },
        )
    }

    private fun assertAllRefused(vararg constructors: () -> Any) {
        constructors.forEach { constructor ->
            assertThatThrownBy { constructor() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("MCP_CLIENT grants are dormant")
        }
    }

    @Test
    fun `the guard accepts a party grant`() {
        assertThatCode { requirePublishableGrantee(DelegationGranteeType.PARTY) }.doesNotThrowAnyException()
        assertThatThrownBy { requirePublishableGrantee(DelegationGranteeType.MCP_CLIENT) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("no delegation event may be published")
    }
}
