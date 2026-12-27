// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.referral.integration

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.referral.application.ReferralService
import com.openbank.referral.application.port.out.ReferralAuditRepository
import com.openbank.referral.application.port.out.ReferralInviteRepository
import com.openbank.referral.application.port.out.ReferralQualifyingFactRepository
import com.openbank.referral.application.port.out.ReferralRewardRepository
import com.openbank.referral.domain.InviteStatus
import com.openbank.referral.domain.QualifyingFact
import com.openbank.referral.domain.ReferralInvite
import com.openbank.referral.domain.ReferralReward
import com.openbank.referral.domain.RewardStatus
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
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

    @Inject
    lateinit var invites: ReferralInviteRepository

    @Inject
    lateinit var rewards: ReferralRewardRepository

    @Inject
    lateinit var facts: ReferralQualifyingFactRepository

    @Inject
    lateinit var audit: ReferralAuditRepository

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

    @Test
    fun `nothing is stored under the id of an erased party, before or while the erasure commits`() {
        val erased = UUID.randomUUID()
        val friend = UUID.randomUUID()
        val program = program()
        val open = invite(program, friend)
        val attributed = invite(program, friend)
        runOnSafeVertxContext { invites.create(open) }
        probe.erase(erased)
        val overlapping = UUID.randomUUID()

        val writes = mapOf<String, suspend (UUID) -> Unit>(
            "referral_invite WHERE referrer_party_id = ?" to { invites.create(invite(program, it)) },
            "referral_invite WHERE referee_party_id = ?" to { invites.attribute(open, it, Instant.now()) },
            "referral_qualifying_fact WHERE party_id = ?" to { facts.recordIfAbsent(fact(it)) },
            "referral_reward WHERE referee_party_id = ?" to { rewards.create(reward(attributed, it), emptyList()) },
        )
        writes.forEach { (rows, write) ->
            assertThatThrownBy { runOnSafeVertxContext { write(erased) } }.describedAs(rows)
                .hasStackTraceContaining("has been erased")
            assertThat(probe.count(rows, erased)).describedAs(rows).isZero()
        }
        probe.writeDuringErasure(overlapping) {
            assertThatThrownBy { runOnSafeVertxContext { invites.create(invite(program, overlapping)) } }
                .hasStackTraceContaining("has been erased")
        }
        assertThat(probe.count("referral_invite WHERE referrer_party_id = ?", overlapping)).isZero()
        // The positive control: the same invite takes a party that is not erased.
        runOnSafeVertxContext { invites.attribute(open, UUID.randomUUID(), Instant.now()) }
        assertThat(probe.count("referral_invite WHERE status = 'ATTRIBUTED' AND id = ?", open.id)).isOne()
    }

    @Test
    fun `a late audit entry is written without the erased party`() {
        val erased = UUID.randomUUID()
        val friend = UUID.randomUUID()
        val invite = UUID.randomUUID()
        probe.erase(erased)

        runOnSafeVertxContext { audit.append("INVITE_ATTRIBUTED", invite, "$erased", "referee=$erased", Instant.now()) }
        runOnSafeVertxContext { audit.append("INVITE_ATTRIBUTED", invite, "$friend", "referee=$friend", Instant.now()) }

        val entry = "referral_audit_event WHERE aggregate_id = ? AND actor = ? AND details = ?"
        assertThat(probe.count(entry, invite, "erased", "referee=erased")).isOne()
        assertThat(probe.count(entry, invite, "$friend", "referee=$friend")).isOne()
    }

    @Test
    fun `each invite loses its client key exactly once when the referrer is erased`() {
        val referrer = UUID.randomUUID()
        val friend = UUID.randomUUID()
        val campaign = program()
        val open = invite(campaign, referrer)
        val shared = invite(campaign, referrer)
        runOnSafeVertxContext {
            invites.create(open)
            invites.create(shared)
            invites.attribute(shared, friend, Instant.now())
        }

        fun storedKeys(): List<String> = runOnSafeVertxContext {
            listOf(open, shared).map { invite ->
                checkNotNull(invites.findByToken(ReferralService.hash(invite.token))).idempotencyKey
            }
        }

        probe.erase(friend)
        assertThat(storedKeys()).containsExactly(open.idempotencyKey, shared.idempotencyKey)

        assertThat(probe.erase(referrer)).isEqualTo(mapOf("referral_invite" to "ANONYMISED:2"))
        val replacements = storedKeys()
        assertThat(replacements).doesNotHaveDuplicates()
        replacements.forEach { key -> assertThat(UUID.fromString(key).toString()).isEqualTo(key) }
        assertThat(runOnSafeVertxContext { invites.findByIdempotencyKey(open.idempotencyKey) }).isNull()
        assertThat(runOnSafeVertxContext { invites.findByIdempotencyKey(shared.idempotencyKey) }).isNull()

        assertThat(probe.erase(referrer)).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
        assertThat(storedKeys()).isEqualTo(replacements)
    }

    @Test
    fun `an open invite of an erased party ends`() {
        val erased = UUID.randomUUID()
        val open = invite(program(), erased)
        runOnSafeVertxContext { invites.create(open) }

        probe.erase(erased)

        assertThat(probe.count("referral_invite WHERE status = 'EXPIRED' AND id = ?", open.id)).isOne()
    }

    @Test
    fun `an erasure of the referrer between the read and the attribution is not undone`() {
        val friend = UUID.randomUUID()
        val before = UUID.randomUUID()
        val read = invite(program(), before)
        runOnSafeVertxContext { invites.create(read) }
        probe.erase(before)
        assertThatThrownBy { runOnSafeVertxContext { invites.attribute(read, friend, Instant.now()) } }
            .hasStackTraceContaining("has been erased")

        val during = UUID.randomUUID()
        val open = invite(program(), during)
        runOnSafeVertxContext { invites.create(open) }
        probe.writeDuringErasure(during) {
            assertThatThrownBy { runOnSafeVertxContext { invites.attribute(open, friend, Instant.now()) } }
                .hasStackTraceContaining("has been erased")
        }

        assertThat(probe.count("referral_invite WHERE referrer_party_id = ?", before)).isZero()
        assertThat(probe.count("referral_invite WHERE referee_party_id = ?", friend)).isZero()
    }

    @Test
    fun `an erasure that waits for an attribution removes the referrer and keeps the referee`() {
        val referrer = UUID.randomUUID()
        val friend = UUID.randomUUID()
        val open = invite(program(), referrer)
        runOnSafeVertxContext { invites.create(open) }

        probe.eraseDuringWrite(
            referrer,
            "UPDATE referral_invite SET status = 'ATTRIBUTED', referee_party_id = '$friend' WHERE referrer_party_id = ?",
        )

        assertThat(probe.count("referral_invite WHERE referrer_party_id = ?", referrer)).isZero()
        assertThat(probe.count("referral_invite WHERE idempotency_key = ?", open.idempotencyKey)).isZero()
        assertThat(probe.count("referral_invite WHERE status = 'ATTRIBUTED' AND referee_party_id = ?", friend)).isOne()
    }

    @Test
    fun `an outcome that overlaps an erasure settles the reward and restores neither party`() {
        val referrer = UUID.randomUUID()
        val friend = UUID.randomUUID()
        val invite = invite(program(), referrer)
        val reward = reward(invite, friend)
        runOnSafeVertxContext { invites.create(invite) }
        runOnSafeVertxContext { rewards.create(reward, emptyList()) }

        // The outcome starts while the row still names the referrer and has to wait for the change of it.
        probe.whileChanging(
            "UPDATE referral_reward SET referrer_party_id = gen_random_uuid() WHERE referrer_party_id = ?",
            referrer,
        ) {
            runOnSafeVertxContext {
                rewards.outcome(reward.rewardReference, "REWARDED", Instant.now(), outcome(reward))
            }
        }

        assertThat(probe.count("referral_reward WHERE referrer_party_id = ?", referrer)).isZero()
        assertThat(probe.count("referral_reward WHERE status = 'REWARDED' AND referee_party_id = ?", friend)).isOne()
        assertThat(probe.count("referral_reward WHERE rewarded_at IS NOT NULL AND id = ?", reward.id)).isOne()

        probe.erase(friend)
        runOnSafeVertxContext { rewards.outcome(reward.rewardReference, "REVERSED", Instant.now(), outcome(reward)) }
        assertThat(probe.count("referral_reward WHERE referee_party_id = ?", friend)).isZero()
        assertThat(probe.count("referral_reward WHERE status = 'REVERSED' AND id = ?", reward.id)).isOne()
    }

    private fun outcome(reward: ReferralReward) = OutboxMessage(
        eventId = UUID.randomUUID(),
        aggregateId = reward.id,
        eventType = "RewardOutcome",
        payload = "{}",
        createdAt = Instant.now(),
    )

    private fun program(): UUID = UUID.randomUUID().also { program ->
        probe.update(
            "INSERT INTO referral_program (id, name, version, reward_amount, currency, qualifying_event, " +
                "attribution_window_ends_at, status, maker, created_at) " +
                "VALUES (?, ?, 1, 10, 'CZK', 'account.created', now() + interval '1 day', 'PUBLISHED', 'it', now())",
            program,
            "it-$program",
        )
    }

    private fun invite(program: UUID, referrer: UUID) = UUID.randomUUID().let { id ->
        ReferralInvite(
            id = id,
            programId = program,
            token = "token-$id",
            referrerPartyId = referrer,
            refereePartyId = null,
            status = InviteStatus.ISSUED,
            expiresAt = Instant.now().plusSeconds(3600),
            idempotencyKey = "key-$referrer-$id",
            attributedAt = null,
            referralLink = null,
        )
    }

    private fun fact(partyId: UUID) = QualifyingFact(
        id = UUID.randomUUID(),
        partyId = partyId,
        eventName = "account.opened",
        eventId = "event-${UUID.randomUUID()}",
        sourceRef = null,
        occurredAt = Instant.now(),
        recordedAt = Instant.now(),
    )

    private fun reward(invite: ReferralInvite, referee: UUID) = ReferralReward(
        id = UUID.randomUUID(),
        inviteId = invite.id,
        programId = invite.programId,
        referrerPartyId = invite.referrerPartyId,
        refereePartyId = referee,
        qualificationEventId = "event",
        rewardReference = "reward-${invite.id}",
        amount = BigDecimal.TEN,
        currency = "CZK",
        status = RewardStatus.REWARD_REQUESTED,
        createdAt = Instant.now(),
        requestedAt = Instant.now(),
        rewardedAt = null,
    )

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        refer(referrer = partyId, referee = UUID.randomUUID())
        refer(referrer = UUID.randomUUID(), referee = partyId)
    }

    private fun refer(referrer: UUID, referee: UUID) {
        val program = program()
        val invite = UUID.randomUUID()
        probe.update(
            "INSERT INTO referral_invite (id, program_id, token_hash, referrer_party_id, referee_party_id, status, " +
                "expires_at, idempotency_key, referral_link) " +
                "VALUES (?, ?, ?, ?, ?, 'ATTRIBUTED', now() + interval '1 day', ?, 'https://example.test/r')",
            invite,
            program,
            "hash-$invite",
            referrer,
            referee,
            "key-$referrer-$invite",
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
            "referral_invite WHERE idempotency_key LIKE 'key-' || CAST(? AS text) || '-%'",
            "referral_reward WHERE ? IN (referrer_party_id, referee_party_id)",
            "referral_qualifying_fact WHERE party_id = ?",
            "referral_audit_event WHERE CAST(? AS text) IN (actor, substr(details, 9))",
        )
    }
}
