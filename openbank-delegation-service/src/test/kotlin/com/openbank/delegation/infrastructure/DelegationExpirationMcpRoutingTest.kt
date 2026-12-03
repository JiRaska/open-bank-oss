// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.usecase.McpJktRefHasher
import com.openbank.delegation.domain.event.DelegationExpired
import com.openbank.delegation.domain.event.McpClientGrantExpired
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.libs.domain.event.DomainEvent
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

/**
 * ADR-0384 D2. An expiring MCP_CLIENT grant is published as McpClientGrantExpired (its own topic)
 * and the sweep still expires every PARTY grant in the same batch. Before the fix the sweep built a
 * DelegationExpired for the MCP grant, whose dormancy guard threw and failed the whole batch.
 */
class DelegationExpirationMcpRoutingTest {
    private val repository = mockk<DelegationRepository>()
    private val threshold = OffsetDateTime.of(2026, 12, 2, 7, 0, 0, 0, ZoneOffset.UTC)
    private val job = DelegationExpirationJob().also {
        it.delegationRepo = repository
        it.clock = Clock.fixed(threshold.toInstant(), ZoneOffset.UTC)
        it.jktRefs = McpJktRefHasher(Optional.of("k".repeat(McpJktRefHasher.MIN_KEY_BYTES)), false)
    }
    private val jkt = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"

    private fun grant(type: DelegationGranteeType) = DelegationGrant(
        grantorPartyId = UUID.randomUUID(),
        granteePartyId = if (type == DelegationGranteeType.MCP_CLIENT) {
            DelegationGrant.mcpClientGranteeId("mcp-client")
        } else {
            UUID.randomUUID()
        },
        granteeType = type,
        granteeClientId = "mcp-client".takeIf { type == DelegationGranteeType.MCP_CLIENT },
        granteeKeyThumbprint = jkt.takeIf { type == DelegationGranteeType.MCP_CLIENT },
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = UUID.randomUUID(),
        capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
        validFrom = threshold.minusDays(10),
        validTo = threshold.minusMinutes(1),
        status = DelegationStatus.ACTIVE,
        createdAt = threshold.minusDays(10),
        updatedAt = threshold.minusDays(10),
    )

    @Test
    fun `an MCP grant expires onto its own topic and does not stop the party grants behind it`() {
        val mcp = grant(DelegationGranteeType.MCP_CLIENT)
        val party = grant(DelegationGranteeType.PARTY)
        val published = mutableMapOf<UUID, DomainEvent>()
        every { repository.findExpiredActive(any()) } returns Uni.createFrom().item(listOf(mcp, party))
        every { repository.markExpired(any(), any(), any(), any()) } answers {
            published[firstArg()] = arg(3)
            Uni.createFrom().item(true)
        }

        val expired = job.buildSweepPipeline(threshold).await().indefinitely()

        assertThat(expired).isEqualTo(2)
        val mcpEvent = published.getValue(mcp.id) as McpClientGrantExpired
        assertThat(mcpEvent.reasonCode).isEqualTo("expiry")
        assertThat(mcpEvent.jktRef).matches("[0-9a-f]{64}").isNotEqualTo(jkt)
        assertThat(mcpEvent.occurredAt).isEqualTo(Instant.parse("2026-12-02T07:00:00Z"))
        assertThat(published.getValue(party.id)).isInstanceOf(DelegationExpired::class.java)
    }

    @Test
    fun `no key configured - jktRef is absent, never an unkeyed digest`() {
        val unkeyed = McpJktRefHasher(Optional.empty(), false)
        assertThat(unkeyed.refOf(jkt)).isNull()
        assertThat(McpJktRefHasher(Optional.of("short"), false).refOf(jkt)).isNull()
    }

    @Test
    fun `a required key that is missing or short stops the service from starting`() {
        assertThatThrownBy { McpJktRefHasher(Optional.empty(), true) }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { McpJktRefHasher(Optional.of("x".repeat(31)), true) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `the key length is counted in UTF-8 bytes, not characters`() {
        // 16 characters, 32 bytes: long enough. 31 ASCII characters: not.
        assertThat(McpJktRefHasher(Optional.of("ř".repeat(16)), true).refOf(jkt)).matches("[0-9a-f]{64}")
        assertThat(McpJktRefHasher(Optional.of("ř".repeat(15)), false).refOf(jkt)).isNull()
    }
}
