// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.infrastructure.persistence.repository.ProductShadowQueueRepositoryImpl
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The onOpen shadow queue against a real Postgres (V43): two concurrent claimers never take the same row
 * (`SKIP LOCKED`), a stale claim is reclaimed with one more attempt, and a long rule id is stored, not a
 * poison write. The scheduler is disabled so it cannot drain the rows this test seeds.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
@TestProfile(ProductShadowQueueClaimIT.NoShadowProfile::class)
class ProductShadowQueueClaimIT {

    class NoShadowProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("openbank.account.product-shadow.enabled" to "false")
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
    fun `two concurrent claims never return the same row`() {
        val seeded = seed(40).toSet()
        val (first, second) = runBlocking {
            val a = async(Dispatchers.IO) { onEventLoop { queue.claim(25) } }
            val b = async(Dispatchers.IO) { onEventLoop { queue.claim(25) } }
            awaitAll(a, b)
        }
        val firstIds = first.map { it.id }.toSet()
        val secondIds = second.map { it.id }.toSet()
        assertThat(firstIds intersect secondIds).isEmpty()
        assertThat(firstIds + secondIds).isSubsetOf(seeded).hasSize(40)
    }

    @Test
    fun `a stale claim is reclaimed with one more attempt`() {
        val id = seed(1, status = "CLAIMED", claimedAt = "'2000-01-01T00:00:00Z'").single()
        val reclaimed = onEventLoop { queue.claim(10) }
        assertThat(reclaimed.map { it.id }).containsExactly(id)
        assertThat(reclaimed.single().attempts).isEqualTo(1)
    }

    @Test
    fun `a rule id longer than the column is stored truncated, never a poison write`() {
        val id = seed(1).single()
        onEventLoop { queue.claim(10) }
        onEventLoop { queue.complete(id, ShadowCompletion("DIVERGED", "r".repeat(300))) }
        assertThat(onEventLoop { queue.claim(10) }).isEmpty()
        assertThat(onEventLoop { queue.purgeDone(0) }).isEqualTo(1)
    }
}
