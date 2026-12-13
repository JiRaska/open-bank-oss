// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.infrastructure.persistence.repository.ProductShadowQueueRepositoryImpl
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The onOpen shadow queue against a real Postgres (V43): a row locked by another claimer is skipped, never waited for
 * (`SKIP LOCKED`, asserted with a lock held open), a stale claim is reclaimed with one more attempt, and a long rule id is stored, not a
 * poison write. The scheduler is disabled so it cannot drain the rows this test seeds.
 */
@QuarkusTest
@TestProfile(ProductShadowQueueClaimIT.NoShadowProfile::class)
class ProductShadowQueueClaimIT {

    class NoShadowProfile : QuarkusTestProfile {
        // Own boot with only the shared Postgres+Redpanda resource: global resources from other ITs
        // (extra brokers, fixed-port stubs) must not start in, or reorder, this profile's boot.
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_it"),
            ),
        )

        override fun getConfigOverrides(): Map<String, String> =
            mapOf("openbank.account.product-shadow.enabled" to "false")
    }

    private companion object {
        const val LOCK_WAIT_BOUND_MS = 5_000L
    }

    @Inject
    lateinit var queue: ProductShadowQueueRepositoryImpl

    @Inject
    lateinit var sf: Mutiny.SessionFactory

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun sql(statement: String) = onEventLoop {
        sf.withTransaction { s -> s.createNativeQuery<Int>(statement).executeUpdate() }.awaitSuspending()
    }

    private fun connection(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun seed(count: Int, status: String = "PENDING", claimedAt: String = "NULL"): List<UUID> {
        sql("DELETE FROM account_product_shadow_input")
        val ids = List(count) { UUID.randomUUID() }
        val now = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1)
        ids.forEach { id ->
            sql(
                "INSERT INTO account_product_shadow_input " +
                    "(id, account_id, status, attempts, next_attempt_at, claimed_at, created_at) VALUES " +
                    "('$id', '${UUID.randomUUID()}', '$status', 0, '$now', $claimedAt, '$now')",
            )
        }
        return ids
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS) // a claim that waits on the lock would otherwise hang
    fun `a row locked by another claimer is skipped at once, not waited for`() {
        val seeded = seed(5)
        val held = seeded.first()
        connection().use { c ->
            c.autoCommit = false
            // Another claimer's open transaction holds this row's lock for the whole of the second claim.
            c.prepareStatement("SELECT id FROM account_product_shadow_input WHERE id = ?::uuid FOR UPDATE").use {
                it.setString(1, held.toString())
                it.executeQuery().use { rs -> assertThat(rs.next()).isTrue() }
            }
            val started = System.nanoTime()
            val claimed = onEventLoop { queue.claim(10) }.map { it.id }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertThat(claimed).containsExactlyInAnyOrderElementsOf(seeded - held)
            assertThat(
                elapsedMs,
            ).describedAs("SKIP LOCKED must not wait on the held row").isLessThan(LOCK_WAIT_BOUND_MS)
            c.rollback()
        }
    }

    @Test
    fun `a stale claim is reclaimed with one more attempt`() {
        val id = seed(1, status = "CLAIMED", claimedAt = "'2000-01-01T00:00:00Z'").single()
        val reclaimed = onEventLoop { queue.claim(10) }
        assertThat(reclaimed.map { it.id }).containsExactly(id)
        assertThat(reclaimed.single().attempts).isEqualTo(1)
    }

    @Test
    fun `a claim whose row was reclaimed by another claimer can no longer write it`() {
        val id = seed(1).single()
        val original = onEventLoop { queue.claim(10) }.single()
        // The lease expires and another claimer takes the row over with a fresh token.
        sql("UPDATE account_product_shadow_input SET claimed_at = '2000-01-01T00:00:00Z' WHERE id = '$id'")
        val takeover = onEventLoop { queue.claim(10) }.single()
        assertThat(takeover.claimToken).isNotEqualTo(original.claimToken)

        assertThat(onEventLoop { queue.touch(original) }).isFalse()
        assertThat(onEventLoop { queue.complete(original, ShadowCompletion("AGREED")) }).isFalse()
        assertThat(onEventLoop { queue.retryLater(original, "TRANSIENT_FAILURE") }).isFalse()
        // The new holder's writes still land, exactly once.
        assertThat(onEventLoop { queue.complete(takeover, ShadowCompletion("AGREED")) }).isTrue()
        assertThat(onEventLoop { queue.complete(takeover, ShadowCompletion("AGREED")) }).isFalse()
    }

    @Test
    fun `a rule id longer than the column is stored truncated, never a poison write`() {
        val id = seed(1).single()
        val item = onEventLoop { queue.claim(10) }.single()
        assertThat(item.id).isEqualTo(id)
        assertThat(onEventLoop { queue.complete(item, ShadowCompletion("DIVERGED", "r".repeat(300))) }).isTrue()
        assertThat(onEventLoop { queue.claim(10) }).isEmpty()
        assertThat(onEventLoop { queue.purgeDone(0) }).isEqualTo(1)
    }
}
