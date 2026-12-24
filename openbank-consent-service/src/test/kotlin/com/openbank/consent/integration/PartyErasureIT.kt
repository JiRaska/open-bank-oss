// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.integration

import com.openbank.consent.it.ConsentPostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.quarkus.test.common.QuarkusTestResource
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
@QuarkusTestResource(SuppressionPersistenceIT.InMemoryKafkaResource::class)
@QuarkusTestResource(ConsentPostgresRedisTestResource::class)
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
        val consent = UUID.randomUUID()
        probe.update(
            "INSERT INTO consents (id, party_id, grantee_id, grantee_type, grantee_name, valid_from, valid_to, " +
                "ip_address) VALUES (?, ?, 'PSDCZ-TEST', 'TPP', 'Test TPP', now(), now() + interval '1 day', '192.0.2.1')",
            consent,
            partyId,
        )
        probe.update("INSERT INTO consent_accounts (consent_id, iban) VALUES (?, 'CZ6508000000192000145399')", consent)
        probe.update(
            "INSERT INTO suppressions (id, party_id, scope, reason_code, source, created_by, created_at) " +
                "VALUES (?, ?, 'ALL', 'CUSTOMER_REQUEST', 'it', 'it', now())",
            UUID.randomUUID(),
            partyId,
        )
    }

    private companion object {
        val REPORT = mapOf(
            "consents" to "RETAINED:1",
            "consent_accounts" to "RETAINED:1",
            "consents.ip_address,user_agent" to "RETAINED_PENDING_DECISION:1",
            "suppressions" to "RETAINED_PENDING_DECISION:1",
        )
        val HELD = listOf(
            "consents WHERE party_id = ?",
            "suppressions WHERE party_id = ?",
        )
    }
}
