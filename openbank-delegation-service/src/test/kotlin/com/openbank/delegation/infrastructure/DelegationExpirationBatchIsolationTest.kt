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
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The expiry sweep expires each grant in isolation. Before the hotfix an expiring MCP_CLIENT grant
 * made the sweep build a DelegationExpired whose dormancy guard throws, the exception aborted the
 * stream, and every PARTY grant after it stayed ACTIVE past validTo.
 */
class DelegationExpirationBatchIsolationTest {
    private val repository = mockk<DelegationRepository>()
    private val now = OffsetDateTime.of(2026, 12, 2, 7, 0, 0, 0, ZoneOffset.UTC)
    private val job = DelegationExpirationJob().also {
        it.delegationRepo = repository
        it.clock = Clock.fixed(now.toInstant(), ZoneOffset.UTC)
        it.jktRefs = McpJktRefHasher(Optional.empty(), false)
    }

    private fun grant(type: DelegationGranteeType) = DelegationGrant(
        grantorPartyId = UUID.randomUUID(),
        granteePartyId = if (type == DelegationGranteeType.MCP_CLIENT) {
            DelegationGrant.mcpClientGranteeId("mcp-client")
        } else {
            UUID.randomUUID()
        },
        granteeType = type,
        granteeClientId = "mcp-client".takeIf { type == DelegationGranteeType.MCP_CLIENT },
        granteeKeyThumbprint = "J".repeat(43).takeIf { type == DelegationGranteeType.MCP_CLIENT },
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = UUID.randomUUID(),
        capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
        validFrom = now.minusDays(10),
        validTo = now.minusMinutes(1),
        status = DelegationStatus.ACTIVE,
        createdAt = now.minusDays(10),
        updatedAt = now.minusDays(10),
    )

    @Test
    fun `an MCP grant first in the batch expires onto its own topic and the party grant still expires`() {
        val mcp = grant(DelegationGranteeType.MCP_CLIENT)
        val party = grant(DelegationGranteeType.PARTY)
        val events = mutableMapOf<UUID, DomainEvent?>()
        every { repository.findExpiredActive(any()) } returns Uni.createFrom().item(listOf(mcp, party))
        every { repository.markExpired(any(), any(), any(), any()) } answers {
            events[firstArg()] = arg(3)
            Uni.createFrom().item(true)
        }

        val expired = job.buildSweepPipeline(now).await().indefinitely()

        assertThat(expired).isEqualTo(2)
        assertThat(events).containsKeys(mcp.id, party.id)
        assertThat(events[mcp.id]).isInstanceOf(McpClientGrantExpired::class.java)
        assertThat(events[party.id]).isInstanceOf(DelegationExpired::class.java)
    }

    @Test
    fun `one grant that fails does not stop the rest, and the run is not reported as a success`(): Unit = runBlocking {
        val poison = grant(DelegationGranteeType.PARTY)
        val healthy = grant(DelegationGranteeType.PARTY)
        every { repository.findExpiredActive(any()) } returns Uni.createFrom().item(listOf(poison, healthy))
        every { repository.markExpired(poison.id, any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("db fault"))
        every { repository.markExpired(healthy.id, any(), any(), any()) } returns Uni.createFrom().item(true)
        val metrics = mockk<DomainMetrics>()
        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        every { metrics.registerWorkflowLiveness(any(), any()) } returns liveness
        job.domainMetrics = metrics
        job.registerLiveness(StartupEvent())

        val failures = AtomicInteger()
        assertThat(job.buildSweepPipeline(now, failures).await().indefinitely()).isEqualTo(1)
        assertThat(failures.get()).isEqualTo(1)

        job.sweepExpiredGrants()
        verify(exactly = 1) {
            liveness.recordRun(succeeded = 1, failedByReason = mapOf("grant_expiry_failed" to 1))
        }
        verify(exactly = 2) { repository.markExpired(healthy.id, any(), any(), any()) }
    }
}
