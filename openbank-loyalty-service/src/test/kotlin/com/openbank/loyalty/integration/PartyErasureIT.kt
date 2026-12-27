// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.loyalty.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.loyalty.application.port.out.LeafLedgerRepository
import com.openbank.loyalty.application.usecase.EarnLeavesUseCase
import com.openbank.loyalty.domain.LeafEarnSource
import com.openbank.loyalty.domain.LeafEntryType
import com.openbank.loyalty.domain.Leaves
import com.openbank.loyalty.infrastructure.messaging.ReferralQualifiedConsumer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import javax.sql.DataSource

/** `PARTY_ERASED` against a real PostgreSQL: what goes, what stays, replay and partial failure (#15755). */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_loyalty_it")])
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    @Inject
    lateinit var earn: EarnLeavesUseCase

    @Inject
    lateinit var ledger: LeafLedgerRepository

    @Inject
    lateinit var referrals: ReferralQualifiedConsumer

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

        assertThat(probe.reportsWhileWritesFail("benefit_grant", party)).isZero()

        assertThat(held(party)).isEqualTo(before)
        assertThat(probe.erase(party)).isEqualTo(REPORT)
    }

    @Test
    fun `the points of an erased party stay together under one new id`() {
        val party = UUID.randomUUID()
        seed(party)
        val rows = probe.count("leaf_ledger_entry")
        val parties = probe.count("(SELECT DISTINCT party_id FROM leaf_ledger_entry) p")

        probe.erase(party)

        assertThat(probe.count("leaf_ledger_entry")).isEqualTo(rows)
        assertThat(probe.count("(SELECT DISTINCT party_id FROM leaf_ledger_entry) p")).isEqualTo(parties)
        assertThat(probe.count("benefit_grant WHERE idempotency_key = ?", "key-$party")).isZero()
    }

    @Test
    fun `nothing is stored under the id of an erased party, before or while the erasure commits`() {
        val source = LeafEarnSource.LoginStreak
        val overlapping = UUID.randomUUID()
        probe.writeDuringErasure(overlapping) {
            assertThatThrownBy { runOnSafeVertxContext { earn.earn(overlapping, source, UUID.randomUUID()) } }
                .hasStackTraceContaining("erased")
        }
        assertThat(probe.count("leaf_ledger_entry WHERE party_id = ?", overlapping)).isZero()

        val party = UUID.randomUUID()
        runOnSafeVertxContext { earn.earn(party, source, UUID.randomUUID()) }
        val lots = runOnSafeVertxContext { ledger.entriesFor(party) }
        probe.erase(party)
        val expiry = lots.single().copy(id = UUID.randomUUID(), type = LeafEntryType.EXPIRE, remaining = Leaves.ZERO)

        assertThat(runOnSafeVertxContext { ledger.appendExpiries(listOf(expiry), lots.map { it.id }) }).isFalse()
        assertThat(probe.count("leaf_ledger_entry WHERE party_id = ?", party)).isZero()
        assertThat(probe.count("leaf_ledger_entry WHERE remaining_leaves > 0 AND id = ?", lots.single().id)).isOne()
    }

    @Test
    fun `a late qualified referral of an erased party is acked and awards nothing`() {
        val party = UUID.randomUUID()
        probe.erase(party)

        val event = """{"eventType":"Qualified","referrerPartyId":"$party","inviteId":"${UUID.randomUUID()}"}"""
        runOnSafeVertxContext { referrals.consume(event) }

        assertThat(probe.count("leaf_ledger_entry WHERE party_id = ?", party)).isZero()
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `earning after erasure returns a conflict over HTTP without a new lot`() {
        val party = UUID.randomUUID()
        probe.erase(party)

        Given {
            contentType("application/json")
            body("""{"earnSourceId":"LOGIN_STREAK","correlationEventId":"${UUID.randomUUID()}"}""")
        } When {
            post("/api/v1/loyalty/parties/$party/earn")
        } Then {
            statusCode(409)
            contentType("application/json")
            body("code", equalTo("CONFLICT"))
            body("status", equalTo(409))
            body("retryable", equalTo(false))
        }
        assertThat(probe.count("leaf_ledger_entry WHERE party_id = ?", party)).isZero()
    }

    @ParameterizedTest
    @ValueSource(strings = ["application/json", "application/problem+json"])
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `erasure racing a redemption returns a conflict without debiting the lots`(mediaType: String) {
        val party = UUID.randomUUID()
        runOnSafeVertxContext { earn.earn(party, LeafEarnSource.EmergencyBufferReached, UUID.randomUUID()) }
        runOnSafeVertxContext { earn.earn(party, LeafEarnSource.SavingsRateSustained, UUID.randomUUID()) }

        // Hold the marker uncommitted until the request has seen enough leaves and reached the write.
        probe.writeDuringErasure(party) {
            Given {
                contentType("application/json")
                if (mediaType != "application/json") accept("$mediaType, application/json")
                header("Idempotency-Key", UUID.randomUUID().toString())
                body("""{"benefitId":"MONTHLY_MAINTENANCE_FEE_WAIVER"}""")
            } When {
                post("/api/v1/loyalty/parties/$party/redeem")
            } Then {
                statusCode(409)
                contentType(mediaType)
                body("code", equalTo("CONFLICT"))
                body("status", equalTo(409))
                body("retryable", equalTo(false))
                body("outcome", nullValue<String>())
            }
        }
        val untouched = "leaf_ledger_entry WHERE party_id = ? AND remaining_leaves = leaves"
        assertThat(probe.count(untouched, party)).isEqualTo(2L)
        assertThat(probe.count("benefit_grant WHERE party_id = ?", party)).isZero()
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        repeat(2) {
            probe.update(
                "INSERT INTO leaf_ledger_entry (id, party_id, entry_type, leaves, remaining_leaves, earn_source_id, " +
                    "rule_version, correlation_event_id, occurred_at, expires_at) " +
                    "VALUES (?, ?, 'EARN', 10, 10, 'it', 'v1', ?, now(), now() + interval '1 day')",
                UUID.randomUUID(),
                partyId,
                UUID.randomUUID(),
            )
        }
        probe.update(
            "INSERT INTO benefit_grant (id, party_id, benefit_id, price_leaves, status, idempotency_key, " +
                "reserved_at) VALUES (?, ?, 'it', 5, 'RESERVED', ?, now())",
            UUID.randomUUID(),
            partyId,
            "key-$partyId",
        )
    }

    private companion object {
        val REPORT = mapOf(
            "leaf_ledger_entry" to "ANONYMISED:2",
            "benefit_grant" to "ANONYMISED:1",
        )
        val HELD = listOf(
            "leaf_ledger_entry WHERE party_id = ?",
            "benefit_grant WHERE party_id = ?",
        )
    }
}
