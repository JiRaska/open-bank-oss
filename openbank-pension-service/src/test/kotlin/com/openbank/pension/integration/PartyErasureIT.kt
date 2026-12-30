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
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** In-memory delivery against PostgreSQL verifies scoped counts, isolation and replay. */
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
        contribute(contract, employer)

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

    @Test
    fun `a participant who is also the employer counts once per row and only assigned payments follow a contract`() {
        val party = UUID.randomUUID()
        val contract = seed(party)
        contribute(contract, party)
        payment(contract)
        payment(null)
        payment(seed(UUID.randomUUID()))
        val expected = REPORT + mapOf(
            "pension_employer_enrolments" to "RETAINED_PENDING_DECISION:1",
            "pension_contributions" to "RETAINED_PENDING_DECISION:1",
            "pension_unmatched_payments" to "RETAINED_PENDING_DECISION:1",
        )

        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.erase(party)).isEqualTo(expected)
        assertThat(probe.count("pension_unmatched_payments WHERE resolved_contract_id = ?", contract)).isEqualTo(1L)
    }

    private fun payment(contract: UUID?) {
        val payment = UUID.randomUUID()
        probe.update(
            "INSERT INTO pension_unmatched_payments (id, payment_id, amount, currency, value_date, channel, reason, " +
                "status, created_at, resolved_contract_id, resolved_by, resolved_at) " +
                "VALUES (?, ?, 1, 'CZK', CURRENT_DATE, 'EMPLOYER_BATCH', 'UNKNOWN_REFERENCE', ?, now(), ?, ?, ?)",
            payment,
            "it-$payment",
            if (contract == null) "OPEN" else "ASSIGNED",
            contract,
            contract?.let { "erasure-it" },
            contract?.let { Timestamp.from(Instant.now()) },
        )
    }

    private fun contribute(contract: UUID, employer: UUID) {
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
        // A staff search can load this draft before the next test. Every contract needs an elected strategy.
        probe.update(
            "INSERT INTO pension_strategy_elections (id, contract_id, strategy_code, effective_from, elected_at) " +
                "VALUES (-nextval('pension_strategy_elections_id_seq'), ?, 'BALANCED', current_date, now())",
            contract,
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
            "pension_strategy_elections" to "RETAINED_PENDING_DECISION:1",
            "pension_external_cap_usage" to "RETAINED_PENDING_DECISION:1",
            "pension_death_claims" to "RETAINED_PENDING_DECISION:1",
        )
        val HELD = listOf(
            "pension_contracts WHERE participant_party_id = ?",
            "pension_external_cap_usage WHERE participant_party_id = ?",
        )
    }
}
