// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/** `PARTY_ERASED` against a real PostgreSQL: what goes, what stays, replay and partial failure (#15755). */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(DisputeIntegrationAuthzOffProfile::class)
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
    fun `evidence and dispute-only complaints are counted without including another account`() {
        val party = UUID.randomUUID()
        val otherParty = UUID.randomUUID()
        val dispute = seed(party)
        val otherDispute = seed(otherParty)
        evidence(dispute)
        evidence(otherDispute)
        probe.update(
            "INSERT INTO complaints (reference, category, channel, description, dispute_id, received_date, due_date) " +
                "VALUES (?, 'FEES', 'APP', 'it', ?, current_date, current_date)",
            "C-${UUID.randomUUID().toString().take(8)}",
            dispute,
        )
        val before = listOf(evidenceRows(dispute), evidenceRows(otherDispute))
        assertThat(before[0]).hasSize(1)
        assertThat(before[1]).hasSize(1)

        val expected = mapOf(
            "disputes" to "RETAINED_PENDING_DECISION:1",
            "dispute_evidence" to "RETAINED_PENDING_DECISION:1",
            "dispute_timeline" to "RETAINED_PENDING_DECISION:1",
            "complaints" to "RETAINED_PENDING_DECISION:2",
        )
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(listOf(evidenceRows(dispute), evidenceRows(otherDispute))).isEqualTo(before)
        assertThat(probe.count("complaints WHERE dispute_id = ?", dispute)).isEqualTo(1)
    }

    @Test
    fun `a shared account or transaction does not count another party's complaint`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        val account = UUID.randomUUID()
        val transaction = UUID.randomUUID()
        seed(party, account, transaction)
        val otherDispute = seed(other, account, transaction)
        probe.update(
            "INSERT INTO complaints (reference, category, channel, description, dispute_id, received_date, due_date) " +
                "VALUES (?, 'FEES', 'APP', 'it', ?, current_date, current_date)",
            "C-${UUID.randomUUID().toString().take(8)}",
            otherDispute,
        )
        probe.update(
            "INSERT INTO complaints (reference, category, channel, description, account_id, received_date, due_date) " +
                "VALUES (?, 'FEES', 'APP', 'it', ?, current_date, current_date)",
            "C-${UUID.randomUUID().toString().take(8)}",
            account,
        )
        probe.update(
            "INSERT INTO complaints (reference, category, channel, description, " +
                "transaction_id, received_date, due_date) VALUES (?, 'FEES', 'APP', 'it', ?, current_date, current_date)",
            "C-${UUID.randomUUID().toString().take(8)}",
            transaction,
        )

        assertThat(probe.erase(party)).isEqualTo(
            mapOf(
                "disputes" to "RETAINED_PENDING_DECISION:1",
                "dispute_timeline" to "RETAINED_PENDING_DECISION:1",
            ),
        )
        assertThat(probe.erase(other)).isEqualTo(
            mapOf(
                "disputes" to "RETAINED_PENDING_DECISION:1",
                "dispute_timeline" to "RETAINED_PENDING_DECISION:1",
                "complaints" to "RETAINED_PENDING_DECISION:1",
            ),
        )
    }

    @Test
    fun `a complaint linked only through a transaction belongs to its party on replay`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        listOf(seed(party), seed(other)).forEach { dispute ->
            probe.update(
                "INSERT INTO complaints (reference, category, channel, description, " +
                    "transaction_id, received_date, due_date) " +
                    "SELECT ?, 'FEES', 'APP', 'it', transaction_id, current_date, current_date " +
                    "FROM disputes WHERE id = ?",
                "C-${UUID.randomUUID().toString().take(8)}",
                dispute,
            )
        }
        val expected = REPORT + ("complaints" to "RETAINED_PENDING_DECISION:2")
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.erase(other)).isEqualTo(expected)
    }

    private fun evidence(dispute: UUID) {
        probe.update(
            "INSERT INTO dispute_evidence (dispute_id, submitted_by, evidence_type, " +
                "description, sequence, record_hash) " +
                "VALUES (?, 'it', 'DOCUMENT', 'synthetic evidence', 1, ?)",
            dispute,
            "a".repeat(64),
        )
    }

    private fun evidenceRows(dispute: UUID): List<String> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT row_to_json(e)::text FROM dispute_evidence e WHERE dispute_id = ? ORDER BY id",
        )
            .use { statement ->
                statement.setObject(1, dispute)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(
        partyId: UUID,
        account: UUID = UUID.randomUUID(),
        transaction: UUID = UUID.randomUUID(),
    ): UUID {
        val dispute = UUID.randomUUID()
        probe.update(
            "INSERT INTO disputes (id, reference, transaction_id, account_id, party_id, dispute_type, amount, " +
                "transaction_date) VALUES (?, ?, ?, ?, ?, 'DUPLICATE', 10, current_date)",
            dispute,
            "D-${dispute.toString().take(8)}",
            transaction,
            account,
            partyId,
        )
        probe.update(
            "INSERT INTO dispute_timeline (dispute_id, event_type, description) VALUES (?, 'OPENED', 'it')",
            dispute,
        )
        probe.update(
            "INSERT INTO complaints (reference, category, channel, description, account_id, received_date, due_date) " +
                "VALUES (?, 'FEES', 'APP', 'it', ?, current_date, current_date)",
            "C-${dispute.toString().take(8)}",
            account,
        )
        return dispute
    }

    private companion object {
        val REPORT = mapOf(
            "disputes" to "RETAINED_PENDING_DECISION:1",
            "dispute_timeline" to "RETAINED_PENDING_DECISION:1",
            "complaints" to "RETAINED_PENDING_DECISION:1",
        )
        val HELD = listOf(
            "disputes WHERE party_id = ?",
        )
    }
}
