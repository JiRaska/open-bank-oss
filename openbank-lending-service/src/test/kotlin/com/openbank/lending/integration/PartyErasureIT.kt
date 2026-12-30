// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** `PARTY_ERASED` against a real PostgreSQL: what goes, what stays, replay and partial failure (#15755). */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    @Inject
    lateinit var sessions: Mutiny.SessionFactory

    @Inject
    lateinit var erasure: PartyDataErasure

    private val probe by lazy { PartyErasureProbe(connector, dataSource) }

    @Test
    fun `an erasure reports what is kept and why, and a second delivery reports the same`() {
        val party = UUID.randomUUID()
        seed(party)
        seed(UUID.randomUUID())
        val before = held(party)

        assertThat(probe.erase(party)).isEqualTo(REPORT)
        assertThat(probe.erase(party)).isEqualTo(REPORT)

        assertThat(held(party)).isEqualTo(before)
    }

    @Test
    fun `a party without data here is answered too`() {
        assertThat(probe.erase(UUID.randomUUID())).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
    }

    @Test
    fun `a decline review is reported and remains unchanged on replay`() {
        val party = UUID.randomUUID()
        val application = application(party, "DECLINED")
        probe.update(
            "INSERT INTO loan_decline_review (id, application_id, party_id, requested_at, engine_outcome, " +
                "engine_decided_at, status) VALUES (?, ?, ?, now(), 'DECLINED', now(), 'REQUESTED')",
            UUID.randomUUID(),
            application,
            party,
        )
        val before = reviewRows(party)
        assertThat(before).hasSize(1)

        val expected = mapOf(
            "loan_application (no loan)" to "RETAINED_PENDING_DECISION:1",
            "loan_decline_review" to "RETAINED_PENDING_DECISION:1",
        )
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(reviewRows(party)).isEqualTo(before)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a caller that already read data keeps its own writable transaction`() {
        val party = UUID.randomUUID()
        application(party, "DECLINED")
        val readOnly = VertxContextSupport.subscribeAndAwait {
            sessions.withTransaction { caller ->
                caller.createNativeQuery("SELECT 1", Int::class.javaObjectType).singleResult.flatMap {
                    CoroutineScope(Dispatchers.Unconfined).async { erasure.erase(party) }.asUni()
                }.flatMap { items ->
                    assertThat(items).hasSize(1)
                    caller.createNativeQuery("SHOW transaction_read_only", String::class.java).singleResult
                }
            }
        }
        assertThat(readOnly).isEqualTo("off")
    }

    @Test
    fun `a loan booked between counts cannot split the application from its loan`() {
        val party = UUID.randomUUID()
        val approved = application(party, "APPROVED")
        val report = dataSource.connection.use { writer ->
            writer.autoCommit = false
            // The first count reads loan. Hold the second, on loan_application, until booking commits.
            writer.createStatement().use { it.execute("LOCK TABLE loan_application IN ACCESS EXCLUSIVE MODE") }
            insertLoan(writer, approved, party)
            val pid = writer.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                    rows.next()
                    rows.getInt(1)
                }
            }
            val result = CompletableFuture.supplyAsync { probe.erase(party) }
            try {
                waitForApplicationRead(pid)
                writer.commit()
            } finally {
                writer.rollback()
            }
            result.get(15, TimeUnit.SECONDS)
        }
        assertThat(report).isEqualTo(mapOf("loan_application (no loan)" to "RETAINED_PENDING_DECISION:1"))
        val after = mapOf("loan" to "RETAINED:1", "loan_application (with a loan)" to "RETAINED:1")
        assertThat(probe.erase(party)).isEqualTo(after)
    }

    private fun waitForApplicationRead(blocker: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val waiting = "pg_locks WHERE relation = 'loan_application'::regclass AND mode = 'AccessShareLock' " +
            "AND NOT granted AND ? = ANY(pg_blocking_pids(pid))"
        while (probe.count(waiting, blocker) == 0L && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(probe.count(waiting, blocker)).isEqualTo(1)
    }

    private fun reviewRows(party: UUID): List<String> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT row_to_json(r)::text FROM loan_decline_review r WHERE party_id = ? ORDER BY id",
        )
            .use { statement ->
                statement.setObject(1, party)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        val paid = application(partyId, "APPROVED")
        application(partyId, "DECLINED")
        dataSource.connection.use { insertLoan(it, paid, partyId) }
    }

    private fun insertLoan(connection: Connection, application: UUID, party: UUID) {
        connection.prepareStatement(
            "INSERT INTO loan (application_id, party_id, principal, currency, nominal_annual_rate, term_periods, " +
                "method, first_due_date, contract_number, status) " +
                "VALUES (?, ?, 1000, 'CZK', 0.05, 12, 'ANNUITY', current_date, ?, 'CLOSED')",
        ).use {
            it.setObject(1, application)
            it.setObject(2, party)
            it.setString(3, "UV-2026-${(100_000_000..999_999_999).random()}")
            assertThat(it.executeUpdate()).isEqualTo(1)
        }
    }

    private fun application(partyId: UUID, status: String): UUID {
        val application = UUID.randomUUID()
        probe.update(
            "INSERT INTO loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
                "term_periods, first_due_date, status, proposed_by) " +
                "VALUES (?, ?, 1000, 'CZK', 0.05, 12, current_date, CAST(? AS application_status), 'it')",
            application,
            partyId,
            status,
        )
        return application
    }

    private companion object {
        val REPORT = mapOf(
            "loan" to "RETAINED:1",
            "loan_application (with a loan)" to "RETAINED:1",
            "loan_application (no loan)" to "RETAINED_PENDING_DECISION:1",
        )
        val HELD = listOf(
            "loan WHERE party_id = ?",
            "loan_application WHERE party_id = ?",
        )
    }
}
