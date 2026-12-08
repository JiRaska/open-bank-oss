// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.it.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * ADR-0383 D6 proposal expiry, driven by the REAL scheduler against real PostgreSQL (CLAUDE.md: a
 * direct call supplies the Vert.x context a scheduler-dispatched method lacks, so it proves
 * nothing). Proves: due PENDING rows become EXPIRED with exactly one `PaymentProposalExpired`
 * outbox row each (same transaction — the status and the event are never seen apart), nothing
 * else moves, the sweep is idempotent across ticks, and a party whose create lock is held
 * elsewhere (a create in flight, or another replica's sweep) is skipped rather than waited on.
 */
@QuarkusTest
@QuarkusTestResource(PaymentProposalExpirySweepIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(PaymentProposalExpirySweepIT.FastSweepProfile::class)
class PaymentProposalExpirySweepIT {

    class InMemoryKafka : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> = InMemoryConnector.switchOutgoingChannelsToInMemory(
            "delegation-events-out",
            "payment-proposal-events-out",
            "spend-reservation-state-out",
            "approval-events-out",
        )

        override fun stop() = InMemoryConnector.clear()
    }

    /** Dispatch off, so every enqueued event is still in the outbox to be counted. */
    class FastSweepProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.delegation.payment-proposals.expiry-cron" to "*/2 * * * * ?",
            // Shared with McpConnectionActivityRetentionIT (#16650): one scheduler-enabled boot.
            "openbank.delegation.mcp-activity-retention.every" to "2s",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    @Inject
    lateinit var meters: MeterRegistry

    // Literals: a QuarkusTestProfile loads in a different classloader (CLAUDE.md).
    private val party = UUID.fromString("0198f2aa-0000-7000-8000-00000000b001")
    private val lockedParty = UUID.fromString("0198f2aa-0000-7000-8000-00000000b002")
    private val account = UUID.fromString("0198f2aa-0000-7000-8000-00000000b003")
    private val poisonParty = UUID.fromString("0198f2aa-0000-7000-8000-00000000b004")
    private val bystanderParty = UUID.fromString("0198f2aa-0000-7000-8000-00000000b005")

    @Test
    fun `the real scheduler expires due pending proposals once each, emits the event, and touches nothing else`() {
        val expiredBefore = expiredCounter()
        val grant = seedGrant(party)
        val due = seedProposal(party, grant, "PENDING", expiresAgo = true)
        val dueToo = seedProposal(party, grant, "PENDING", expiresAgo = true)
        val live = seedProposal(party, grant, "PENDING", expiresAgo = false)
        val approved = seedProposal(party, grant, "APPROVED", expiresAgo = true)

        assertThat(await { status(due) == "EXPIRED" && status(dueToo) == "EXPIRED" })
            .describedAs("a scheduler-dispatched sweep must expire both; never means it lost the Vert.x context")
            .isTrue()
        assertThat(events(due, "PaymentProposalExpired")).isEqualTo(1)
        assertThat(events(dueToo, "PaymentProposalExpired")).isEqualTo(1)
        assertThat(revision(due)).describedAs("moved through the aggregate: revision advanced by one").isEqualTo(1)

        Thread.sleep(SETTLE_MILLIS)
        assertThat(status(live)).isEqualTo("PENDING")
        assertThat(status(approved))
            .describedAs("only PENDING expires; APPROVED is the customer's")
            .isEqualTo("APPROVED")
        assertThat(events(live, "PaymentProposalExpired") + events(approved, "PaymentProposalExpired")).isZero()
        assertThat(events(due, "PaymentProposalExpired")).describedAs("idempotent across ticks").isEqualTo(1)
        assertThat(expiredCounter() - expiredBefore).describedAs("the funnel hears each expiry once").isEqualTo(2.0)
    }

    @Test
    fun `a party whose create lock is held elsewhere is skipped, not waited on, and expired once it is free`() {
        val grant = seedGrant(lockedParty)
        val due = seedProposal(lockedParty, grant, "PENDING", expiresAgo = true)
        jdbc().use { holder ->
            holder.autoCommit = false
            holder.prepareStatement(
                "select pg_advisory_xact_lock(hashtextextended('payment-proposal:' || ?, 0))",
            ).use {
                it.setString(1, lockedParty.toString())
                it.executeQuery().close()
            }
            Thread.sleep(SETTLE_MILLIS)
            assertThat(status(due))
                .describedAs("the party lock is held, so no sweep may write this party")
                .isEqualTo("PENDING")
            holder.rollback()
        }
        assertThat(await { status(due) == "EXPIRED" }).describedAs("released lock: the next tick expires it").isTrue()
        assertThat(events(due, "PaymentProposalExpired")).isEqualTo(1)
    }

    @Test
    fun `a row that cannot be expired is isolated and parked, and starves neither its party nor others`() {
        val grant = seedGrant(poisonParty)
        // Oldest due row, so it is the first the sweep reaches. A well-formed hash that does not
        // describe the payload: the aggregate refuses to load it, exactly as for a malformed legacy row.
        val poison =
            seedProposal(poisonParty, grant, "PENDING", expiresAgo = true, hashOverride = BAD_HASH, hoursOld = 30)
        val healthy = seedProposal(poisonParty, grant, "PENDING", expiresAgo = true)
        val healthyToo = seedProposal(poisonParty, grant, "PENDING", expiresAgo = true)
        val bystander = seedProposal(bystanderParty, seedGrant(bystanderParty), "PENDING", expiresAgo = true)

        assertThat(
            await { listOf(healthy, healthyToo, bystander).all { status(it) == "EXPIRED" } },
        ).describedAs("the poison row must not roll back its party's other rows, nor block other parties")
            .isTrue()
        listOf(healthy, healthyToo, bystander).forEach {
            assertThat(events(it, "PaymentProposalExpired")).isEqualTo(1)
        }
        assertThat(await { parkedGauge() >= 1.0 }).describedAs("the failing row is parked and visible").isTrue()

        Thread.sleep(SETTLE_MILLIS)
        assertThat(status(poison)).isEqualTo("PENDING")
        assertThat(events(poison, "PaymentProposalExpired")).isZero()
        assertThat(revision(poison)).describedAs("nothing was written for the poison row").isZero()
    }

    private fun parkedGauge(): Double =
        meters.find("openbank.delegation.payment_proposal.expiry.parked").gauge()?.value() ?: 0.0

    private fun expiredCounter(): Double = meters.get("openbank.mcp.customer.proposals.unclassified")
        .tag("stage", "expired").counter().count()

    private fun jdbc(): Connection = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private fun payload() = PaymentProposalPayload(
        operationType = PaymentProposalOperationType.DOMESTIC_PAYMENT,
        debtorAccountId = account,
        creditorIban = IBAN,
        creditorName = "Elektrarna Praha a.s.",
        amount = BigDecimal("1250.50"),
        currency = "CZK",
    )

    private fun seedGrant(grantor: UUID): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id, valid_from, status,
                     grantee_type, grantee_client_id, grantee_key_thumbprint)
                values (?, ?, ?, 'ACCOUNT', ?, now() - interval '1 day', 'ACTIVE', 'MCP_CLIENT', ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, id)
                it.setObject(2, grantor)
                it.setObject(3, DelegationGrant.mcpClientGranteeId(CLIENT))
                it.setObject(4, account)
                it.setString(5, CLIENT)
                // chk_delegation_grantee_binding (V41): an MCP_CLIENT grant is bound to a key or a connection.
                it.setString(6, JKT)
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
        return id
    }

    private fun seedProposal(
        owner: UUID,
        grant: UUID,
        status: String,
        expiresAgo: Boolean,
        hashOverride: String? = null,
        hoursOld: Long = DUE_AGE_HOURS,
    ): UUID {
        val id = UUID.randomUUID()
        val created = if (expiresAgo) Instant.now().minus(hoursOld, ChronoUnit.HOURS) else Instant.now()
        val p = payload()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_payment_proposals
                    (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, creditor_iban,
                     creditor_name, amount, currency, payload_sha256, status, created_at, expires_at, decided_at)
                values (?, ?, ?, ?, 'DOMESTIC_PAYMENT', ?, ?, ?, 1250.50, 'CZK', ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use {
                it.setObject(1, id)
                it.setObject(2, owner)
                it.setObject(3, grant)
                it.setString(4, CLIENT)
                it.setObject(5, account)
                it.setString(6, p.creditorIban)
                it.setString(7, p.creditorName)
                it.setString(8, hashOverride ?: PaymentProposal.canonicalSha256(id, owner, p))
                it.setString(9, status)
                it.setTimestamp(10, Timestamp.from(created))
                it.setTimestamp(11, Timestamp.from(created.plus(24, ChronoUnit.HOURS)))
                it.setTimestamp(12, if (status == "PENDING") null else Timestamp.from(created))
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
        }
        return id
    }

    private fun <T> single(sql: String, id: UUID, read: (java.sql.ResultSet) -> T): T = jdbc().use { c ->
        c.prepareStatement(sql).use {
            it.setObject(1, id)
            it.executeQuery().use { rs ->
                check(rs.next())
                read(rs)
            }
        }
    }

    private fun status(id: UUID): String =
        single("select status from delegation_payment_proposals where id = ?", id) { it.getString(1) }

    private fun revision(id: UUID): Long =
        single("select revision from delegation_payment_proposals where id = ?", id) { it.getLong(1) }

    private fun events(id: UUID, type: String): Int = single(
        "select count(*) from delegation_outbox where aggregate_id = ? and event_type = '$type'",
        id,
    ) { it.getInt(1) }

    private fun await(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + BUDGET_NANOS
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(POLL_MILLIS)
        }
        return ready()
    }

    private companion object {
        const val CLIENT = "mcp-hosted-reference"
        const val IBAN = "CZ6508000000192000145399"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val POLL_MILLIS = 250L
        const val SETTLE_MILLIS = 5_000L
        const val DUE_AGE_HOURS = 25L
        val BAD_HASH = "0".repeat(64)
        const val BUDGET_NANOS = 45_000_000_000L
    }
}
