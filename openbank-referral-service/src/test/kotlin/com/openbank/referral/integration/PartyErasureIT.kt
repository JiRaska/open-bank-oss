// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.referral.integration

import com.openbank.libs.testing.containers.PostgresTestResource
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
@QuarkusTestResource(PostgresTestResource::class)
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    private val probe by lazy { PartyErasureProbe(connector, dataSource) }

    @Test
    fun `an erasure removes this party only, and a second delivery finds nothing`() {
        val party = UUID.randomUUID()
        val other = UUID.randomUUID()
        seed(party)
        seed(other)
        val before = held(other)
        assertThat(held(party)).doesNotContain(0L)

        assertThat(probe.erase(party)).isEqualTo(REPORT)

        assertThat(held(party)).containsOnly(0L)
        assertThat(held(other)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
    }

    @Test
    fun `a failure in the last step undoes all of it and reports nothing`() {
        val party = UUID.randomUUID()
        seed(party)
        val before = held(party)

        assertThat(probe.reportsWhileWritesFail("referral_audit_event", party)).isZero()

        assertThat(held(party)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(REPORT)
    }

    @Test
    fun `the other person of a referral keeps theirs`() {
        val erased = UUID.randomUUID()
        val friend = UUID.randomUUID()
        refer(referrer = erased, referee = friend)

        probe.erase(erased)

        assertThat(probe.count("referral_invite WHERE referee_party_id = ? AND referral_link IS NULL", friend)).isOne()
        assertThat(probe.count("referral_reward WHERE referee_party_id = ?", friend)).isOne()
        assertThat(
            probe.count("referral_audit_event WHERE actor = 'erased' AND details = ?", "referee=$friend"),
        ).isOne()
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        refer(referrer = partyId, referee = UUID.randomUUID())
        refer(referrer = UUID.randomUUID(), referee = partyId)
    }

    private fun refer(referrer: UUID, referee: UUID) {
        val program = UUID.randomUUID()
        val invite = UUID.randomUUID()
        probe.update(
            "INSERT INTO referral_program (id, name, version, reward_amount, currency, qualifying_event, " +
                "attribution_window_ends_at, status, maker, created_at) " +
                "VALUES (?, ?, 1, 10, 'CZK', 'account.created', now() + interval '1 day', 'PUBLISHED', 'it', now())",
            program,
            "it-$program",
        )
        probe.update(
            "INSERT INTO referral_invite (id, program_id, token_hash, referrer_party_id, referee_party_id, status, " +
                "expires_at, idempotency_key, referral_link) " +
                "VALUES (?, ?, ?, ?, ?, 'ATTRIBUTED', now() + interval '1 day', ?, 'https://example.test/r')",
            invite,
            program,
            "hash-$invite",
            referrer,
            referee,
            "key-$invite",
        )
        probe.update(
            "INSERT INTO referral_reward (id, invite_id, program_id, referrer_party_id, referee_party_id, " +
                "qualification_event_id, reward_reference, amount, currency, status, created_at) " +
                "VALUES (?, ?, ?, ?, ?, 'event', ?, 10, 'CZK', 'PENDING', now())",
            UUID.randomUUID(),
            invite,
            program,
            referrer,
            referee,
            "reward-$invite",
        )
        probe.update(
            "INSERT INTO referral_qualifying_fact (id, party_id, event_name, event_id, source_ref, occurred_at, " +
                "recorded_at) VALUES (?, ?, 'account.created', ?, 'account', now(), now())",
            UUID.randomUUID(),
            referee,
            "event-$invite",
        )
        probe.update(
            "INSERT INTO referral_audit_event (id, type, aggregate_id, actor, details, occurred_at) " +
                "VALUES (?, 'INVITE_ATTRIBUTED', ?, ?, ?, now())",
            UUID.randomUUID(),
            invite,
            referrer.toString(),
            "referee=$referee",
        )
    }

    private companion object {
        val REPORT = mapOf(
            "referral_invite" to "ANONYMISED:2",
            "referral_reward" to "ANONYMISED:2",
            "referral_qualifying_fact" to "ANONYMISED:1",
            "referral_audit_event" to "ANONYMISED:2",
        )
        val HELD = listOf(
            "referral_invite WHERE ? IN (referrer_party_id, referee_party_id)",
            "referral_reward WHERE ? IN (referrer_party_id, referee_party_id)",
            "referral_qualifying_fact WHERE party_id = ?",
            "referral_audit_event WHERE CAST(? AS text) IN (actor, substr(details, 9))",
        )
    }
}
