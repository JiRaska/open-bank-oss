// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.integration

import com.openbank.campaign.application.port.out.JourneySignaller
import com.openbank.campaign.infrastructure.temporal.TemporalJourneySignaller
import com.openbank.campaign.it.CampaignPostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/** `PARTY_ERASED` against a real PostgreSQL: what goes, what stays, replay and partial failure (#15755). */
@QuarkusTest
@QuarkusTestResource(CampaignRestContractIT.NoBrokerNoWorkerResource::class)
@QuarkusTestResource(CampaignPostgresRedisTestResource::class)
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    private val probe by lazy { PartyErasureProbe(connector, dataSource) }

    private val journeys = mockk<TemporalJourneySignaller>()

    @BeforeEach
    fun noTemporal() {
        coEvery { journeys.signalConsentRevoked(any(), any()) } returns Unit
        QuarkusMock.installMockForType(journeys, JourneySignaller::class.java)
    }

    @Test
    fun `an erasure removes this party only, and a second delivery finds nothing`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        seed(party)
        seed(other)
        val before = held(other)
        assertThat(held(party)).doesNotContain(0L)

        assertThat(probe.erase(party)).isEqualTo(REPORT)

        assertThat(held(party)).containsOnly(0L)
        assertThat(held(other)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
    }

    @Test
    fun `a failure in the last step undoes all of it and reports nothing`() {
        val party = UUID.randomUUID()
        seed(party)
        val before = held(party)

        assertThat(probe.reportsWhileWritesFail("campaign_bulk_runs", party)).isZero()

        assertThat(held(party)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(REPORT)
    }

    @Test
    fun `a running journey is told to stop`() {
        val party = UUID.randomUUID()
        seed(party)

        probe.erase(party)

        coVerify(exactly = 1) { journeys.signalConsentRevoked(any(), party) }
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        val campaign = UUID.randomUUID()
        val run = UUID.randomUUID()
        probe.update(
            "INSERT INTO campaigns (id, name, goal, product_kind, segment_name, segment_version, steps_json, state, " +
                "created_by, created_at, updated_at) VALUES (?, 'erasure', 'goal', 'NONE', 'actives', 1, '[]', " +
                "'ACTIVE', 'it', now(), now())",
            campaign,
        )
        probe.update(
            "INSERT INTO enrolments (id, campaign_id, party_id, state, started_at) VALUES (?, ?, ?, 'ACTIVE', now())",
            UUID.randomUUID(),
            campaign,
            partyId,
        )
        probe.update(
            "INSERT INTO send_log (id, campaign_id, party_id, step_order, outcome, occurred_at) " +
                "VALUES (?, ?, ?, 0, 'SENT', now())",
            UUID.randomUUID(),
            campaign,
            partyId,
        )
        probe.update(
            "INSERT INTO campaign_journey_start_intents (campaign_id, party_id, enrolment_id, journey_type, source, " +
                "experiment_cohort, lease_until) VALUES (?, ?, ?, 'LINEAR', 'DIRECT', 'TREATMENT', now() + interval '1 hour')",
            campaign,
            partyId,
            UUID.randomUUID(),
        )
        probe.update(
            "INSERT INTO campaign_send_handoff_intents (send_id, campaign_id, party_id, step_order, channel) " +
                "VALUES (?, ?, ?, 0, 'EMAIL')",
            UUID.randomUUID(),
            campaign,
            partyId,
        )
        probe.update(
            "INSERT INTO campaign_bulk_runs (id, campaign_id, state, cursor_party_id, page_size, created_by, " +
                "created_at, updated_at) VALUES (?, ?, 'COMPLETED', ?, 10, 'it', now(), now())",
            run,
            campaign,
            partyId,
        )
        probe.update("INSERT INTO campaign_bulk_recipients (run_id, party_id) VALUES (?, ?)", run, partyId)
    }

    private companion object {
        val REPORT = mapOf(
            "campaign_journey_start_intents" to "ERASED:1",
            "campaign_send_handoff_intents" to "ERASED:1",
            "campaign_bulk_recipients" to "ERASED:1",
            "send_log" to "ERASED:1",
            "enrolments" to "ERASED:1",
            "campaign_bulk_runs" to "ANONYMISED:1",
        )
        val HELD = listOf(
            "campaign_journey_start_intents WHERE party_id = ?",
            "campaign_send_handoff_intents WHERE party_id = ?",
            "campaign_bulk_recipients WHERE party_id = ?",
            "send_log WHERE party_id = ?",
            "enrolments WHERE party_id = ?",
            "campaign_bulk_runs WHERE cursor_party_id = ?",
        )
    }
}
