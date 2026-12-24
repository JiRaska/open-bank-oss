// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.integration

import com.openbank.campaign.application.port.out.EnrolmentRepository
import com.openbank.campaign.application.port.out.JourneySignaller
import com.openbank.campaign.application.port.out.JourneyType
import com.openbank.campaign.application.port.out.SendLogRepository
import com.openbank.campaign.application.usecase.BulkRunStore
import com.openbank.campaign.application.usecase.ClaimedBulkRun
import com.openbank.campaign.application.usecase.JourneyStartIntent
import com.openbank.campaign.application.usecase.JourneyStartIntentStore
import com.openbank.campaign.application.usecase.JourneyStartSource
import com.openbank.campaign.application.usecase.RecipientAdmissionState
import com.openbank.campaign.domain.model.Channel
import com.openbank.campaign.domain.model.Enrolment
import com.openbank.campaign.domain.model.EnrolmentState
import com.openbank.campaign.domain.model.SendOutcome
import com.openbank.campaign.domain.model.SendRecord
import com.openbank.campaign.infrastructure.temporal.TemporalJourneySignaller
import com.openbank.campaign.it.CampaignPostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** `PARTY_ERASED` against a real PostgreSQL: what stops, what stays, replay and partial failure (#15755). */
@QuarkusTest
@QuarkusTestResource(CampaignRestContractIT.NoBrokerNoWorkerResource::class)
@QuarkusTestResource(CampaignPostgresRedisTestResource::class)
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    @Inject
    lateinit var enrolments: EnrolmentRepository

    @Inject
    lateinit var runs: BulkRunStore

    @Inject
    lateinit var intents: JourneyStartIntentStore

    @Inject
    lateinit var sends: SendLogRepository

    private val probe by lazy { PartyErasureProbe(connector, dataSource) }

    private val journeys = mockk<TemporalJourneySignaller>()

    @BeforeEach
    fun noTemporal() {
        coEvery { journeys.signalConsentRevoked(any(), any()) } returns Unit
        QuarkusMock.installMockForType(journeys, JourneySignaller::class.java)
    }

    @Test
    fun `an erasure stops contact and keeps the history, and a second delivery changes nothing`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        seed(party)
        seed(other)
        val before = held(other)
        assertThat(held(party)).doesNotContain(0L)

        assertThat(probe.erase(party)).isEqualTo(QUEUED + KEPT)

        assertThat(probe.count(ACTIVE, party)).isZero()
        assertThat(probe.count("enrolments WHERE completed_at IS NOT NULL AND party_id = ?", party)).isEqualTo(1L)
        assertThat(probe.count("campaign_journey_start_intents WHERE party_id = ?", party)).isZero()
        assertThat(probe.count(WAITING, party)).isZero()
        assertThat(held(other)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(KEPT)
    }

    @Test
    fun `a failure in the last write undoes all of it and reports nothing`() {
        val party = UUID.randomUUID()
        seed(party)
        val before = held(party)

        assertThat(probe.reportsWhileWritesFail("campaign_bulk_recipients", party)).isZero()

        assertThat(held(party)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(QUEUED + KEPT)
    }

    @Test
    fun `a step that read the enrolment before the erasure cannot make it active again`() {
        val party = UUID.randomUUID()
        seed(party)
        val read = runOnSafeVertxContext { enrolments.listByParty(party) }.single()
        assertThat(runOnSafeVertxContext { enrolments.update(read.copy(currentStep = 1)) }).isTrue()

        probe.erase(party)

        assertThat(runOnSafeVertxContext { enrolments.update(read.copy(currentStep = 2)) }).isFalse()
        assertThat(probe.count(ACTIVE, party)).isZero()
        assertThat(probe.count("enrolments WHERE current_step = 1 AND party_id = ?", party)).isOne()
    }

    @Test
    fun `an erased party cannot be enrolled again, another one can`() {
        val party = UUID.randomUUID()
        seed(party)
        val campaign = runOnSafeVertxContext { enrolments.listByParty(party) }.single().campaignId
        probe.erase(party)
        probe.update("DELETE FROM enrolments WHERE party_id = ?", party)

        assertThat(enrol(campaign, party)).isFalse()
        assertThat(probe.count("enrolments WHERE party_id = ?", party)).isZero()
        assertThat(runOnSafeVertxContext { enrolments.isErased(party) }).isTrue()
        assertThat(enrol(campaign, UUID.randomUUID())).isTrue()
    }

    @Test
    fun `a bulk run that is under way goes on without the erased party`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val admitting = run("RUNNING", owner)
        recipient(admitting, "STARTING", party)
        probe.erase(party)

        val claim = ClaimedBulkRun(runOnSafeVertxContext { runs.find(admitting) }!!, owner)
        runOnSafeVertxContext { runs.markRecipient(claim, party, RecipientAdmissionState.SKIPPED) }
        assertThatThrownBy {
            val lost = claim.copy(leaseOwner = UUID.randomUUID())
            runOnSafeVertxContext { runs.markRecipient(lost, party, RecipientAdmissionState.SKIPPED) }
        }.hasStackTraceContaining("lease was lost")

        val preparing = run("PREPARING", owner)
        val snapshot = ClaimedBulkRun(runOnSafeVertxContext { runs.find(preparing) }!!, owner)
        runOnSafeVertxContext { runs.appendAudience(snapshot, listOf(party, other)) }
        assertThat(probe.count("campaign_bulk_recipients WHERE run_id = ?", preparing)).isOne()
        assertThat(probe.count("campaign_bulk_recipients WHERE party_id = ?", party)).isZero()
    }

    @Test
    fun `a write that meets a running erasure waits for it and stores nothing`() {
        val owner = UUID.randomUUID()
        val campaign = campaign()
        val preparing = run("PREPARING", owner)
        val claim = ClaimedBulkRun(runOnSafeVertxContext { runs.find(preparing) }!!, owner)
        val other = UUID.randomUUID()
        val writes = mapOf<String, suspend (UUID) -> Unit>(
            "campaign_bulk_recipients" to { runs.appendAudience(claim, listOf(other, it)) },
            "campaign_journey_start_intents" to { assertThat(intents.begin(intent(campaign, it))).isNull() },
            "enrolments" to { assertThat(enrolments.enrol(enrolment(campaign, it))).isFalse() },
            "campaign_send_handoff_intents" to {
                assertThat(sends.reserveHandoff(UUID.randomUUID(), campaign, it, 0, Channel.EMAIL)).isFalse()
            },
            "send_log" to {
                val suppressed = SendOutcome.SUPPRESSED_CONSENT
                sends.record(SendRecord(UUID.randomUUID(), campaign, it, 0, suppressed, Instant.now()))
            },
        )
        writes.forEach { (table, write) ->
            val party = UUID.randomUUID()
            whileOpen(
                party,
                "pg_advisory_xact_lock",
                "INSERT INTO erased_parties (party_id, erased_at) VALUES (?, now())",
            ) { runOnSafeVertxContext { write(party) } }
            assertThat(probe.count("$table WHERE party_id = ?", party)).describedAs(table).isZero()
        }
        assertThat(probe.count("campaign_bulk_recipients WHERE party_id = ?", other)).isOne()
    }

    @Test
    fun `no channel may contact an erased party`() {
        val campaign = campaign()
        val erased = UUID.randomUUID()
        val other = UUID.randomUUID()
        probe.erase(erased)

        Channel.entries.forEach { channel ->
            val answers = listOf(erased, other).map { party ->
                runOnSafeVertxContext { sends.reserveHandoff(UUID.randomUUID(), campaign, party, 0, channel) }
            }
            assertThat(answers).describedAs("$channel").containsExactly(false, true)
        }
        assertThat(
            probe.count("campaign_send_handoff_intents WHERE party_id = ? AND channel = 'BANNER'", other),
        ).isZero()
    }

    @Test
    fun `an erasure that meets a running write waits for it and removes what it stored`() {
        val campaign = campaign()
        val held = run("HELD")
        mapOf(
            "campaign_bulk_recipients" to
                "INSERT INTO campaign_bulk_recipients (run_id, party_id) VALUES ('$held', ?)",
            "campaign_journey_start_intents" to
                "INSERT INTO campaign_journey_start_intents (campaign_id, party_id, enrolment_id, journey_type, " +
                "source, experiment_cohort) VALUES ('$campaign', ?, gen_random_uuid(), 'LINEAR', 'DIRECT', 'TREATMENT')",
        ).forEach { (table, insert) ->
            val party = UUID.randomUUID()
            whileOpen(party, "pg_advisory_xact_lock_shared", insert) { probe.erase(party) }
            assertThat(probe.count("$table WHERE party_id = ?", party)).describedAs(table).isZero()
        }
    }

    /** Runs [action] against an open transaction that holds the lock of [party] and has made [change]. */
    private fun whileOpen(party: UUID, lock: String, change: String, action: () -> Unit) =
        dataSource.connection.use { other ->
            other.autoCommit = false
            other.prepareStatement("SELECT $lock(hashtextextended('party-erasure:' || ?, 0))").use {
                it.setString(1, party.toString())
                it.executeQuery()
            }
            other.prepareStatement(change).use {
                it.setObject(1, party)
                it.executeUpdate()
            }
            val running = CompletableFuture.runAsync(action)
            val giveUp = Instant.now().plusSeconds(WAIT_SECONDS)
            while (!waiting() && !running.isDone && Instant.now().isBefore(giveUp)) Thread.sleep(50)
            val waited = waiting()
            other.commit()
            running.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertThat(waited).describedAs("it has to wait for the lock").isTrue()
        }

    private fun waiting(): Boolean = probe.count(
        "pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND wait_event = 'advisory'",
    ) > 0

    private fun intent(campaign: UUID, party: UUID) = JourneyStartIntent(
        campaign,
        party,
        UUID.randomUUID(),
        JourneyType.LINEAR,
        JourneyStartSource.DIRECT,
        null,
        Instant.now(),
    )

    @Test
    fun `a start is stored once for a party that is not erased`() {
        val campaign = campaign()
        val party = UUID.randomUUID()
        val first = runOnSafeVertxContext { intents.begin(intent(campaign, party)) }
        val second = runOnSafeVertxContext { intents.begin(intent(campaign, party)) }

        assertThat(first?.enrolmentId).isNotNull().isEqualTo(second?.enrolmentId)
        assertThat(probe.count("campaign_journey_start_intents WHERE party_id = ?", party)).isOne()
    }

    private fun enrolment(campaign: UUID, party: UUID) =
        Enrolment(UUID.randomUUID(), campaign, party, EnrolmentState.ACTIVE, 0, Instant.now(), null)

    private fun enrol(campaign: UUID, party: UUID): Boolean = runOnSafeVertxContext {
        enrolments.enrol(enrolment(campaign, party))
    }

    @Test
    fun `every journey that may have started is told to stop`() {
        val party = UUID.randomUUID()
        seed(party)

        probe.erase(party)

        // The active enrolment and the start intent share a campaign; the two unfinished recipients have their own.
        coVerify(exactly = 3) { journeys.signalConsentRevoked(any(), party) }
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        val campaign = campaign()
        val run = UUID.randomUUID()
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
        probe.update(
            "INSERT INTO campaign_bulk_recipients (run_id, party_id, state) VALUES (?, ?, 'ADMITTED')",
            run,
            partyId,
        )
        val waiting = UUID.randomUUID()
        probe.update(
            "INSERT INTO campaign_bulk_runs (id, campaign_id, state, page_size, created_by, created_at, updated_at) " +
                "VALUES (?, ?, 'HELD', 10, 'it', now(), now())",
            waiting,
            campaign,
        )
        probe.update("INSERT INTO campaign_bulk_recipients (run_id, party_id) VALUES (?, ?)", waiting, partyId)
        listOf("STARTING", "FAILED").forEach { recipient(run("HELD"), it, partyId) }
    }

    private fun campaign(): UUID = UUID.randomUUID().also { id ->
        probe.update(
            "INSERT INTO campaigns (id, name, goal, product_kind, segment_name, segment_version, steps_json, state, " +
                "created_by, created_at, updated_at) VALUES (?, 'erasure', 'goal', 'NONE', 'actives', 1, '[]', " +
                "'ACTIVE', 'it', now(), now())",
            id,
        )
    }

    /** With a campaign of its own, because a campaign has at most one run that is not finished. */
    private fun run(state: String, leaseOwner: UUID? = null): UUID = UUID.randomUUID().also { id ->
        probe.update(
            "INSERT INTO campaign_bulk_runs (id, campaign_id, state, page_size, created_by, created_at, updated_at, " +
                "lease_owner, lease_until) VALUES (?, ?, '$state', 10, 'it', now(), now(), ?, " +
                "CASE WHEN '$state' = 'HELD' THEN NULL ELSE now() + interval '1 hour' END)",
            id,
            campaign(),
            leaseOwner,
        )
    }

    private fun recipient(run: UUID, state: String, partyId: UUID) = probe.update(
        "INSERT INTO campaign_bulk_recipients (run_id, party_id, state) VALUES (?, ?, '$state')",
        run,
        partyId,
    )

    private companion object {
        const val WAIT_SECONDS = 20L
        const val ACTIVE = "enrolments WHERE state = 'ACTIVE' AND party_id = ?"
        const val WAITING = "campaign_bulk_recipients WHERE state IN ('PENDING', 'STARTING', 'FAILED') AND party_id = ?"
        val QUEUED = mapOf(
            "campaign_journey_start_intents" to "ERASED:1",
            "campaign_bulk_recipients" to "ERASED:3",
        )
        val KEPT = listOf(
            "campaign_bulk_recipients_processed",
            "campaign_send_handoff_intents",
            "send_log",
            "enrolments",
            "campaign_bulk_runs",
        ).associateWith { "RETAINED_PENDING_DECISION:1" }
        val HELD = listOf(
            "campaign_journey_start_intents WHERE party_id = ?",
            "campaign_send_handoff_intents WHERE party_id = ?",
            WAITING,
            "campaign_bulk_recipients WHERE state = 'ADMITTED' AND party_id = ?",
            "send_log WHERE party_id = ?",
            ACTIVE,
            "campaign_bulk_runs WHERE cursor_party_id = ?",
        )
    }
}
