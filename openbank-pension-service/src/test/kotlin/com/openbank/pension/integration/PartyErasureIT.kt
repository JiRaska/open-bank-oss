// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.integration

import com.openbank.libs.testing.gdpr.PartyErasureProbe
import com.openbank.pension.it.PostgresTestResource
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
@QuarkusTestResource(PostgresTestResource::class)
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
    fun `an employer is reported without the contract of the employee`() {
        val employer = UUID.randomUUID()
        val contract = seed(UUID.randomUUID())
        probe.update(
            "INSERT INTO pension_employer_enrolments (contract_id, employer_party_id, enrolled_at) VALUES (?, ?, now())",
            contract,
            employer,
        )
        probe.update(
            "INSERT INTO pension_contributions (id, contract_id, payment_id, source, channel, amount, currency, " +
                "value_date, employer_party_id, received_at) " +
                "VALUES (?, ?, ?, 'EMPLOYER', 'EMPLOYER_BATCH', 1, 'CZK', CURRENT_DATE, ?, now())",
            UUID.randomUUID(),
            contract,
            "it-$contract",
            employer,
        )

        assertThat(probe.erase(employer)).isEqualTo(
            mapOf(
                "pension_employer_enrolments" to "RETAINED_PENDING_DECISION:1",
                "pension_contributions" to "RETAINED_PENDING_DECISION:1",
            ),
        )
    }

    @Test
    fun `a party without data here is answered too`() {
        assertThat(probe.erase(UUID.randomUUID())).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID): UUID {
        val contract = UUID.randomUUID()
        probe.update(
            // Panache allocates positive ids independently of the BIGSERIAL defaults. Keep fixture ids disjoint.
            "INSERT INTO pension_contracts (id, contract_id, participant_party_id, product_line, jurisdiction, " +
                "pack_version, provider_entity_id, provider_type, participant_birth_date, status, " +
                "contribution_amount, contribution_currency, contribution_frequency, created_at, updated_at) " +
                "VALUES (-nextval('pension_contracts_id_seq'), ?, ?, 'DPS', 'CZ', 1, ?, " +
                "'PENSION_COMPANY', DATE '1980-01-01', 'DRAFT', 500, 'CZK', 'MONTHLY', now(), now())",
            contract,
            partyId,
            UUID.randomUUID(),
        )
        probe.update(
            "INSERT INTO pension_death_claims (id, aggregate_id, contract_id, status, body, updated_at) " +
                "VALUES (-nextval('pension_death_claims_id_seq'), ?, ?, 'NOTIFIED', '{}', now())",
            UUID.randomUUID(),
            contract,
        )
        probe.update(
            "INSERT INTO pension_external_cap_usage (participant_party_id, tax_year, cap_group, amount) " +
                "VALUES (?, 2026, 'it', 1)",
            partyId,
        )
        return contract
    }

    private companion object {
        val REPORT = mapOf(
            "pension_contracts" to "RETAINED_PENDING_DECISION:1",
            "pension_external_cap_usage" to "RETAINED_PENDING_DECISION:1",
            "pension_death_claims" to "RETAINED_PENDING_DECISION:1",
        )
        val HELD = listOf(
            "pension_contracts WHERE participant_party_id = ?",
            "pension_external_cap_usage WHERE participant_party_id = ?",
        )
    }
}
