// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.integration

import com.openbank.engagement.application.port.out.PartyArrearsPort
import com.openbank.engagement.infrastructure.kafka.LendingArrearsEventConsumer
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.future
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * The per-loan arrears rule against real Postgres (#19255). The consumer's Panache writes need a
 * Vert.x context, which a bare `@QuarkusTest` thread does not have, so each delivery runs through
 * [VertxContextSupport]. Rows are then read with plain JDBC.
 */
@QuarkusTest
@QuarkusTestResource(LoanArrearsObservationIT.NoKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class LoanArrearsObservationIT {

    class NoKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("engagement-outbox-out") +
                InMemoryConnector.switchIncomingChannelsToInMemory(
                    "campaign-banner-placements-in",
                    "dispute-events-in",
                    "fraud-hold-events-in",
                    "lending-events-in",
                    "party-events-in",
                )

        override fun stop() = InMemoryConnector.clear()
    }

    @Inject
    lateinit var consumer: LendingArrearsEventConsumer

    @Test
    fun `two overdue loans keep the exclusion when only one is cured, and both cured clears it`() {
        val party = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        deliver(first, party, daysPastDue = 12, occurredAt = "2026-08-01T10:00:00Z")
        deliver(second, party, daysPastDue = 4, occurredAt = "2026-08-01T10:00:01Z")
        assertThat(arrearsActive(party)).isTrue()

        deliver(first, party, daysPastDue = 0, occurredAt = "2026-08-10T10:00:00Z")
        assertThat(arrearsActive(party)).isTrue()
        assertThat(overdueLoans(party)).containsExactly(second)

        deliver(second, party, daysPastDue = 0, occurredAt = "2026-08-11T10:00:00Z")
        assertThat(arrearsActive(party)).isFalse()
        assertThat(overdueLoans(party)).isEmpty()
    }

    @Test
    fun `curing the only observed loan keeps the exclusion while lending still reports arrears`() {
        val party = UUID.randomUUID()
        val loan = UUID.randomUUID()

        deliver(loan, party, daysPastDue = 12, occurredAt = "2026-08-01T10:00:00Z")
        assertThat(arrearsActive(party)).isTrue()

        TestPartyArrears.overdue = true
        try {
            deliver(loan, party, daysPastDue = 0, occurredAt = "2026-08-10T10:00:00Z")
            assertThat(arrearsActive(party)).isTrue()
            assertThat(overdueLoans(party)).isEmpty()
        } finally {
            TestPartyArrears.overdue = false
        }
    }

    @Test
    fun `a late or repeated event cannot overwrite a newer observation`() {
        val party = UUID.randomUUID()
        val loan = UUID.randomUUID()

        deliver(loan, party, daysPastDue = 0, occurredAt = "2026-08-10T10:00:00Z")
        assertThat(arrearsActive(party)).isFalse()
        // lending reports no overdue loan in this test; the late overdue event is ignored below

        deliver(loan, party, daysPastDue = 20, occurredAt = "2026-08-01T10:00:00Z")
        assertThat(arrearsActive(party)).isFalse()
        assertThat(overdueLoans(party)).isEmpty()

        deliver(loan, party, daysPastDue = 0, occurredAt = "2026-08-10T10:00:00Z")
        assertThat(overdueLoans(party)).isEmpty()

        deliver(loan, party, daysPastDue = 9, occurredAt = "2026-08-12T10:00:00Z")
        assertThat(arrearsActive(party)).isTrue()
        deliver(loan, party, daysPastDue = 0, occurredAt = "2026-08-12T10:00:00Z")
        assertThat(arrearsActive(party)).isTrue()
        assertThat(overdueLoans(party)).containsExactly(loan)
    }

    private fun deliver(loanId: UUID, partyId: UUID, daysPastDue: Int, occurredAt: String) {
        val payload =
            """{"eventType":"loan.stage_changed","loanId":"$loanId","partyId":"$partyId",""" +
                """"daysPastDue":$daysPastDue,"asOf":"2026-08-01","occurredAt":"$occurredAt"}"""
        VertxContextSupport.subscribeAndAwait {
            Uni.createFrom().completionStage(
                CoroutineScope(Dispatchers.Unconfined).future { consumer.consume(payload) },
            )
        }
    }

    private fun arrearsActive(partyId: UUID): Boolean = openTestDatabase().use { conn ->
        conn.prepareStatement(
            "SELECT 1 FROM party_adverse_state WHERE party_id = ? AND state = 'ARREARS'",
        ).use { st ->
            st.setObject(1, partyId)
            st.executeQuery().use { rs -> rs.next() }
        }
    }

    private fun overdueLoans(partyId: UUID): List<UUID> = openTestDatabase().use { conn ->
        conn.prepareStatement(
            "SELECT loan_id FROM loan_arrears_observation WHERE party_id = ? AND overdue = true ORDER BY loan_id",
        ).use { st ->
            st.setObject(1, partyId)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.getObject(1, UUID::class.java))
                }
            }
        }
    }

    private fun openTestDatabase(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }
}

/**
 * The integration test has no lending service. Default answer is "no open loan is overdue", so a
 * cure still clears when the observation table is empty. A test that needs an unobserved overdue
 * loan sets [overdue] and restores it.
 */
@Alternative
@Priority(1)
@ApplicationScoped
class TestPartyArrears : PartyArrearsPort {
    override suspend fun hasOverdueLoan(partyId: UUID): Boolean = overdue

    companion object {
        @Volatile
        var overdue: Boolean = false
    }
}
