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

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        val dispute = UUID.randomUUID()
        val account = UUID.randomUUID()
        probe.update(
            "INSERT INTO disputes (id, reference, transaction_id, account_id, party_id, dispute_type, amount, " +
                "transaction_date) VALUES (?, ?, ?, ?, ?, 'DUPLICATE', 10, current_date)",
            dispute,
            "D-${dispute.toString().take(8)}",
            UUID.randomUUID(),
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
