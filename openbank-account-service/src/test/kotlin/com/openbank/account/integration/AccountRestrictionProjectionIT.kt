// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.usecase.AccountRestrictionConflictException
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.domain.model.AccountStanding
import com.openbank.account.domain.model.StandingReason
import com.openbank.account.infrastructure.kafka.AccountRestrictionConsumer
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RevisionOutcome
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@QuarkusTest
@TestProfile(AccountRestrictionProjectionIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class AccountRestrictionProjectionIT {

    @Inject
    lateinit var consumer: AccountRestrictionConsumer

    @Inject
    lateinit var projection: AccountRestrictionProjection

    @Inject
    lateinit var standingService: AccountRestrictionStandingService

    @InjectMock
    lateinit var coverage: AccountRestrictionCoverage

    @Inject
    lateinit var objectMapper: ObjectMapper

    @Inject
    lateinit var sessionFactory: Mutiny.SessionFactory

    private val accountId = UUID.randomUUID()
    private val partyId = UUID.randomUUID()
    private val restrictionId = UUID.randomUUID()
    private val freshWatermark: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(30)
    private val staleWatermark: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).minus(Duration.ofHours(2))
    private var coverageBlocked = false

    @BeforeEach
    fun cleanProjection() {
        coverageBlocked = false
        stubCoverage(null)
        onEventLoop {
            sessionFactory.withTransaction { session ->
                session.createNativeQuery<Any>("DELETE FROM account_restriction_projection").executeUpdate()
                    .flatMap {
                        session.createNativeQuery<Any>("DELETE FROM account_restriction_watermark").executeUpdate()
                    }.replaceWithVoid()
            }.awaitSuspending()
        }
    }

    @Test
    fun `an absent watermark makes an empty scope unknown`() {
        val standing = standing()

        assertThat(standing.standing).isNull()
        assertThat(standing.fresh).isFalse()
        assertThat(standing.watermark).isNull()
        assertThat(standing.activeRestrictionIds).isEmpty()
    }

    @Test
    fun `a replay is a duplicate and does not replace the stored snapshot`() {
        val event = snapshot(revision = 1)
        val first = consume(event)
        val stored = stored()
        val replay = consume(event)

        assertThat(first).isEqualTo(RevisionOutcome.APPLY)
        assertThat(replay).isEqualTo(RevisionOutcome.DUPLICATE)
        assertThat(stored()).isEqualTo(stored)
        assertThat(stored().restriction.revision).isEqualTo(1)
        assertThat(stored().watermark).isEqualTo(freshWatermark)
    }

    @Test
    fun `an older hold cannot reorder over a newer release`() {
        assertThat(consume(snapshot(revision = 2, disposition = RestrictionDisposition.RELEASE)))
            .isEqualTo(RevisionOutcome.APPLY)

        assertThat(consume(snapshot(revision = 1))).isEqualTo(RevisionOutcome.STALE)

        assertThat(stored().restriction.disposition).isEqualTo(RestrictionDisposition.RELEASE)
        assertThat(stored().restriction.revision).isEqualTo(2)
        assertThat(standing().standing).isEqualTo(UNRESTRICTED)
    }

    @Test
    fun `an equal revision with different content conflicts without advancing the watermark`() {
        val laterWatermark = freshWatermark.plusSeconds(10)
        assertThat(consume(snapshot(revision = 1))).isEqualTo(RevisionOutcome.APPLY)

        assertThatThrownBy {
            consume(snapshot(revision = 1, disposition = RestrictionDisposition.RELEASE, watermark = laterWatermark))
        }.isInstanceOf(AccountRestrictionConflictException::class.java)

        assertThat(stored().restriction.disposition).isEqualTo(RestrictionDisposition.HOLD)
        assertThat(onEventLoop { projection.watermark() }?.watermark).isEqualTo(freshWatermark)
    }

    @Test
    fun `a release before an old hold retains its tombstone`() {
        consume(snapshot(revision = 8, disposition = RestrictionDisposition.RELEASE))
        consume(snapshot(revision = 3))

        val stored = stored()
        assertThat(stored.restriction.disposition).isEqualTo(RestrictionDisposition.RELEASE)
        assertThat(stored.restriction.revision).isEqualTo(8)
        assertThat(stored.restriction.amount).isNull()
        assertThat(standing().activeRestrictionIds).isEmpty()
    }

    @Test
    fun `an old release cannot lift a newer hold`() {
        consume(snapshot(revision = 4))
        consume(snapshot(revision = 2, disposition = RestrictionDisposition.RELEASE))

        assertThat(stored().restriction.disposition).isEqualTo(RestrictionDisposition.HOLD)
        assertThat(standing().standing).isEqualTo(RESTRICTED)
        assertThat(standing().activeRestrictionIds).containsExactly(restrictionId)
    }

    @Test
    fun `a fresh empty scope is unrestricted`() {
        consume(snapshot(scopeId = UUID.randomUUID()))

        val standing = standing()

        assertThat(standing.fresh).isTrue()
        assertThat(standing.standing).isEqualTo(UNRESTRICTED)
    }

    @Test
    fun `a stale empty scope is unknown rather than unrestricted`() {
        consume(snapshot(scopeId = UUID.randomUUID(), watermark = staleWatermark))

        val standing = standing()

        assertThat(standing.fresh).isFalse()
        assertThat(standing.watermark).isEqualTo(staleWatermark)
        assertThat(standing.standing).isNull()
    }

    @Test
    fun `a stale known full restriction remains restricted`() {
        consume(snapshot(watermark = staleWatermark))

        val standing = standing()

        assertThat(standing.fresh).isFalse()
        assertThat(standing.standing).isEqualTo(RESTRICTED)
    }

    @Test
    fun `party pending restricts standing but limited pocket terms do not`() {
        consume(snapshot(scopeType = "PARTY", scopeId = partyId, disposition = RestrictionDisposition.PENDING))
        consume(
            snapshot(
                restrictionId = UUID.randomUUID(),
                scopeType = "POCKET",
                limited = true,
            ),
        )

        val standing = standing()
        assertThat(standing.standing).isEqualTo(RESTRICTED)
        assertThat(standing.activeRestrictionIds).containsExactly(restrictionId)
        assertThat(stored().restriction.identity.scope).isEqualTo(RestrictionScope.Party(partyId))
    }

    @Test
    fun `party full hold restricts standing`() {
        consume(snapshot(scopeType = "PARTY", scopeId = partyId))

        assertThat(standing().standing).isEqualTo(RESTRICTED)
    }

    @Test
    fun `a later snapshot for another scope does not prove this scope unrestricted`() {
        consume(snapshot(scopeId = UUID.randomUUID(), watermark = freshWatermark.plusSeconds(30)))
        coverageBlocked = true
        stubCoverage(null)

        assertThat(standing().standing).isNull()
    }

    @Test
    fun `a later snapshot after a conflict does not bridge the failed record`() {
        val failedScope = UUID.randomUUID()
        consume(snapshot(revision = 1, scopeId = failedScope))
        assertThatThrownBy {
            consume(snapshot(revision = 1, disposition = RestrictionDisposition.RELEASE, scopeId = failedScope))
        }.isInstanceOf(AccountRestrictionConflictException::class.java)
        consume(
            snapshot(
                restrictionId = UUID.randomUUID(),
                scopeId = UUID.randomUUID(),
                watermark = freshWatermark.plusSeconds(30),
            ),
        )

        assertThat(standing().standing).isNull()
    }

    @Test
    fun `an undeclared reason code is refused without advancing freshness`() {
        val event = objectMapper.readTree(snapshot()).deepCopy<ObjectNode>()
        event.put("reasonCode", "AML_SECRET")

        assertThat(consume(objectMapper.writeValueAsString(event))).isNull()
        coverageBlocked = true
        stubCoverage(null)

        assertThat(onEventLoop { projection.watermark() }).isNull()
        assertThat(standing().standing).isNull()
    }

    @Test
    fun `batch read maps account and party restrictions and retains empty accounts`() {
        val otherAccount = UUID.randomUUID()
        val emptyAccount = UUID.randomUUID()
        val emptyParty = UUID.randomUUID()
        val accountRestriction = UUID.randomUUID()
        val partyRestriction = UUID.randomUUID()
        consume(snapshot(restrictionId = accountRestriction))
        consume(snapshot(restrictionId = partyRestriction, scopeType = "PARTY", scopeId = partyId))

        val result = onEventLoop {
            projection.findForAccounts(
                listOf(
                    accountId to partyId,
                    otherAccount to partyId,
                    emptyAccount to emptyParty,
                ),
            )
        }

        assertThat(result.keys).containsExactlyInAnyOrder(accountId, otherAccount, emptyAccount)
        assertThat(result.getValue(accountId).map { it.restriction.restrictionId })
            .containsExactlyInAnyOrder(accountRestriction, partyRestriction)
        assertThat(result.getValue(otherAccount).map { it.restriction.restrictionId })
            .containsExactly(partyRestriction)
        assertThat(result.getValue(emptyAccount)).isEmpty()
    }

    private fun consume(event: String): RevisionOutcome? = try {
        onEventLoop { consumer.consume(event) }.also {
            if (!coverageBlocked) {
                stubCoverage(objectMapper.readTree(event).get("watermark")?.let { Instant.parse(it.asText()) })
            }
        }
    } catch (failure: Throwable) {
        coverageBlocked = true
        stubCoverage(null)
        throw failure
    }

    private fun stubCoverage(verifiedAt: Instant?) {
        runBlocking {
            Mockito.`when`(coverage.verifiedAt()).thenReturn(verifiedAt)
        }
    }

    private fun stored() = onEventLoop { projection.findById(restrictionId) }!!

    private fun standing() = onEventLoop {
        standingService.standing(accountId, partyId, FRESHNESS)
    }

    private fun snapshot(
        restrictionId: UUID = this.restrictionId,
        revision: Long = 1,
        disposition: RestrictionDisposition = RestrictionDisposition.HOLD,
        scopeType: String = "ACCOUNT",
        scopeId: UUID = accountId,
        watermark: Instant = freshWatermark,
        limited: Boolean = false,
    ): String {
        val event = objectMapper.createObjectNode()
            .put("schemaVersion", 1)
            .put("restrictionId", restrictionId.toString())
            .put("revision", revision)
            .put("source", "LEGAL")
            .put("legalKind", "ENFORCEMENT")
            .put("disposition", disposition.name)
            .put("tippingOff", "NONE")
            .put("contentSha256", "a".repeat(64))
            .put("watermark", watermark.toString())
        event.putObject("scope").put("type", scopeType).put("id", scopeId.toString()).apply {
            if (scopeType == "POCKET") put("currency", "CZK")
        }
        if (disposition == RestrictionDisposition.HOLD) {
            event.putObject("amount").apply {
                if (limited) {
                    put("type", "LIMITED")
                    put("value", "125.50")
                    put("currency", "CZK")
                } else {
                    put("type", "FULL")
                }
            }
        }
        return objectMapper.writeValueAsString(event)
    }

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    class Profile : QuarkusTestProfile

    private companion object {
        val FRESHNESS: Duration = Duration.ofMinutes(5)
        val RESTRICTED = AccountStanding(mayDebit = false, mayCredit = true, reason = StandingReason.ACCOUNT_RESTRICTED)
        val UNRESTRICTED = AccountStanding(mayDebit = true, mayCredit = true, reason = null)
    }
}
