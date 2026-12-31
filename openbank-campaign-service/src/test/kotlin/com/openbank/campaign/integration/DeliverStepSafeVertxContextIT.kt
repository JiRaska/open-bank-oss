// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.integration

import com.openbank.campaign.application.port.out.BannerPlacementPort
import com.openbank.campaign.application.port.out.CampaignMetricsPort
import com.openbank.campaign.application.port.out.CreditOfferGatePort
import com.openbank.campaign.application.port.out.NotificationSendPort
import com.openbank.campaign.application.workflow.CampaignJourneyActivitiesImpl
import com.openbank.campaign.application.workflow.StepOutcome
import com.openbank.campaign.domain.model.Enrolment
import com.openbank.campaign.domain.model.EnrolmentState
import com.openbank.campaign.infrastructure.persistence.PanacheCampaignRepository
import com.openbank.campaign.infrastructure.persistence.PanacheEnrolmentRepository
import com.openbank.campaign.infrastructure.persistence.PanacheSendLogRepository
import com.openbank.campaign.it.CampaignPostgresRedisTestResource
import com.openbank.libs.contact.ContactCounterPort
import com.openbank.libs.contact.ContactPolicy
import com.openbank.libs.contact.ContactPolicyGate
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.agroal.api.AgroalDataSource
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for #18759: `deliverStep` awaits the contact gate's consent and suppression ports
 * (async REST clients that complete on their own thread) and then writes the send log through
 * reactive Hibernate. Under the old `Dispatchers.Unconfined` bridge the continuation after the
 * await ran off the safe Vert.x context and Hibernate Reactive refused it; the gate failed closed
 * and the activity threw. It is driven here the way Temporal drives it, from a plain worker thread,
 * against a real PostgreSQL. The unit tests stub the repositories, so none of them can see it.
 */
@QuarkusTest
@QuarkusTestResource(CampaignRestContractIT.NoBrokerNoWorkerResource::class)
@QuarkusTestResource(CampaignPostgresRedisTestResource::class)
class DeliverStepSafeVertxContextIT {

    @Inject
    lateinit var dataSource: AgroalDataSource

    @Inject
    lateinit var campaigns: PanacheCampaignRepository

    @Inject
    lateinit var enrolments: PanacheEnrolmentRepository

    @Inject
    lateinit var sendLog: PanacheSendLogRepository

    private fun <T> onWorkerThread(block: () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val t = Thread({ runCatching(block).fold(result::set, error::set) }, "temporal-activity-like")
        t.start()
        t.join()
        error.get()?.let { throw AssertionError("activity failed", it) }
        return result.get()
    }

    private suspend fun <T> completedOnForeignThread(value: T): T = CompletableFuture.supplyAsync {
        Thread.sleep(AWAIT_MILLIS)
        value
    }.await()

    @Test
    fun `deliverStep writes the send log after gate ports that complete on a foreign thread`() {
        val campaignId = insertCampaign()
        val partyId = UUID.randomUUID()
        val now = Instant.now()
        onWorkerThread {
            runOnSafeVertxContext {
                enrolments.enrol(
                    Enrolment(UUID.randomUUID(), campaignId, partyId, EnrolmentState.ACTIVE, 0, now, null),
                )
            }
        }
        val gate = ContactPolicyGate(
            consent = { _, _ -> completedOnForeignThread(true) },
            counters = object : ContactCounterPort {
                override suspend fun sendsInWindow(partyId: UUID, windowStart: Instant): Int =
                    sendLog.countRecentForParty(partyId, windowStart.epochSecond)

                override suspend fun impressionsInWindow(partyId: UUID, windowStart: Instant): Int = 0
            },
            suppression = { completedOnForeignThread(emptyList()) },
            // start == end: no quiet period, so the outcome does not depend on the wall clock.
            policy = ContactPolicy(quietHoursStart = 0, quietHoursEnd = 0),
        )
        val sut = CampaignJourneyActivitiesImpl(
            campaigns,
            enrolments,
            sendLog,
            gate,
            mockk<NotificationSendPort>(relaxed = true),
            mockk<BannerPlacementPort>(relaxed = true),
            mockk<CampaignMetricsPort>(relaxed = true),
            mockk<CreditOfferGatePort>(relaxed = true),
            dryRun = true,
        )

        val outcome = onWorkerThread { sut.deliverStep(campaignId, partyId, 0) }

        assertThat(outcome).isEqualTo(StepOutcome.SENT)
        assertThat(sendLogOutcomes(campaignId, partyId)).containsExactly("DRY_RUN")
    }

    private fun sendLogOutcomes(campaignId: UUID, partyId: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT outcome FROM send_log WHERE campaign_id = ? AND party_id = ?").use { s ->
            s.setObject(1, campaignId)
            s.setObject(2, partyId)
            s.executeQuery().use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() }
        }
    }

    private fun insertCampaign(): UUID {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO campaigns (
                    id, name, goal, product_kind, segment_name, segment_version, steps_json,
                    holdout_percent, state, created_by, created_at, updated_at
                ) VALUES (?, 'safe context fixture', 'goal', 'NONE', 'actives', 1, ?, 0, 'ACTIVE', ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setString(
                    2,
                    """
                    [{"order":0,"template":"MARKETING_PRODUCT_OFFER","channel":"EMAIL",
                      "variables":{"offerTitle":"T","offerText":"X","ctaText":"Go"},"delaySeconds":0}]
                    """.trimIndent(),
                )
                statement.setString(3, "fixture")
                statement.setObject(4, now)
                statement.setObject(5, now)
                statement.executeUpdate()
            }
        }
        return id
    }

    private companion object {
        const val AWAIT_MILLIS = 50L
    }
}
