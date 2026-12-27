// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.Test
import java.util.UUID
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
        probe.update(
            "INSERT INTO loan (application_id, party_id, principal, currency, nominal_annual_rate, term_periods, " +
                "method, first_due_date, contract_number, status) " +
                "VALUES (?, ?, 1000, 'CZK', 0.05, 12, 'ANNUITY', current_date, ?, 'CLOSED')",
            paid,
            partyId,
            "UV-2026-${(100_000_000..999_999_999).random()}",
        )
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
