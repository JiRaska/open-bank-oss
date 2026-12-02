// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import com.openbank.libs.security.ReplayClaim
import com.openbank.mcp.DockerRequirement
import io.quarkus.redis.runtime.datasource.ReactiveRedisDataSourceImpl
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.core.Vertx
import io.vertx.mutiny.redis.client.Redis
import io.vertx.mutiny.redis.client.RedisAPI
import io.vertx.redis.client.RedisOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The DPoP replay claim across a primary FAILOVER (ADR-0383 P4, Sentinel HA). A real primary and a
 * real replica; "failover" is what Sentinel does to them: the primary dies, the replica is promoted
 * (`REPLICAOF NO ONE`), and clients reconnect to it. Sentinel's own election and the client's master
 * discovery are not re-tested here (Valkey's and Vert.x's); what is tested is the property this
 * service owns — what the promoted node knows about claims the old primary admitted.
 *
 * Guard-removal proofs (PR evidence): with [ValkeyDpopReplayStore.Durability.NONE] the
 * lagging-replica test admits the same proof twice across the failover (that is the window `WAIT`
 * closes); running `WAIT` on a different pooled connection than the `SET` makes the paused-replica
 * test red (WAIT then returns at once with the connected-replica count).
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class ValkeyReplayFailoverIT {

    private val image = DockerImageName.parse("valkey/valkey:9.1.3-alpine")
    private lateinit var network: Network
    private lateinit var primary: GenericContainer<*>
    private lateinit var replica: GenericContainer<*>
    private val extra = mutableListOf<GenericContainer<*>>()
    private val vertx = Vertx.vertx()
    private val clients = mutableListOf<Redis>()

    private fun node(alias: String, vararg replicaOf: String): GenericContainer<*> =
        GenericContainer(image)
            .withNetwork(network)
            .withNetworkAliases(alias)
            .withExposedPorts(PORT)
            .withCommand(
                "valkey-server", "--requirepass", PASSWORD, "--masterauth", PASSWORD,
                "--save", "", "--appendonly", "no", *replicaOf,
            )

    @BeforeEach
    fun start() {
        DockerRequirement.require("ValkeyReplayFailoverIT")
        network = Network.newNetwork()
        primary = node("primary").also { it.start() }
        replica = node("replica", "--replicaof", "primary", "$PORT").also { it.start() }
        awaitLinkUp(replica)
    }

    @AfterEach
    fun stop() {
        clients.forEach { it.close() }
        (extra + replica + primary).forEach { if (it.isRunning) it.stop() }
        network.close()
        vertx.closeAndAwait()
    }

    private fun ds(node: GenericContainer<*>): ReactiveRedisDataSourceImpl {
        val client = Redis.createClient(
            vertx,
            RedisOptions().setConnectionString("redis://:$PASSWORD@${node.host}:${node.firstMappedPort}"),
        )
        clients += client
        return ReactiveRedisDataSourceImpl(vertx, client, RedisAPI.api(client))
    }

    private fun store(node: GenericContainer<*>, durability: ValkeyDpopReplayStore.Durability = ACK_ONE) =
        ValkeyDpopReplayStore(ds(node), TIMEOUT, HASHER, durability)

    private fun awaitLinkUp(node: GenericContainer<*>) = runBlocking {
        val conn = ds(node)
        repeat(LINK_POLLS) {
            val info = conn.execute("INFO", "replication").awaitSuspending().toString()
            if (info.contains("master_link_status:up")) return@runBlocking
            delay(POLL_MS)
        }
        error("replica link never came up")
    }

    /** What Sentinel does on failover: the old primary is gone and the replica becomes the primary. */
    private fun failover() = runBlocking {
        primary.stop()
        ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
    }

    private fun docker() = DockerClientFactory.instance().client()

    @Test
    fun `a claim the replica acknowledged survives failover - the replay is refused`(): Unit = runBlocking {
        val jti = UUID.randomUUID().toString()
        assertThat(store(primary).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)

        failover()

        assertThat(store(replica).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.REPLAYED)
    }

    @Test
    fun `a claim no replica acknowledged is refused, not admitted`(): Unit = runBlocking {
        docker().pauseContainerCmd(replica.containerId).exec()
        try {
            assertThat(store(primary).firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now()))
                .isEqualTo(ReplayClaim.UNAVAILABLE)
        } finally {
            docker().unpauseContainerCmd(replica.containerId).exec()
        }
    }

    @Test
    fun `control - without WAIT a lagging replica forgets the claim and the proof is admitted twice`(): Unit =
        runBlocking {
            val jti = UUID.randomUUID().toString()
            docker().pauseContainerCmd(replica.containerId).exec()
            val first = store(primary, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, jti, TTL, Instant.now())
            primary.stop()
            docker().unpauseContainerCmd(replica.containerId).exec()
            ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()

            assertThat(first).isEqualTo(ReplayClaim.FIRST_USE)
            assertThat(store(replica, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, jti, TTL, Instant.now()))
                .`as`("the window WAIT exists to close")
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `primary down - claims fail closed until promotion, then recover once a replica is back`(): Unit =
        runBlocking {
            val before = UUID.randomUUID().toString()
            val old = store(primary)
            assertThat(old.firstUse(JKT, before, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)

            primary.stop()
            assertThat(old.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now()))
                .`as`("primary gone, nothing promoted yet")
                .isEqualTo(ReplayClaim.UNAVAILABLE)

            ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
            val promoted = store(replica)
            assertThat(promoted.firstUse(JKT, before, TTL, Instant.now())).isEqualTo(ReplayClaim.REPLAYED)
            assertThat(promoted.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now()))
                .`as`("promoted, but no replica to acknowledge yet")
                .isEqualTo(ReplayClaim.UNAVAILABLE)

            val rejoined = node("rejoined", "--replicaof", "replica", "$PORT").also { it.start(); extra += it }
            awaitLinkUp(rejoined)
            assertThat(promoted.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now()))
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    private companion object {
        const val PORT = 6379
        const val PASSWORD = "failover-it-test-only"
        const val JKT = "jkt-failover"
        const val LINK_POLLS = 100
        const val POLL_MS = 100L
        val TIMEOUT: Duration = Duration.ofMillis(1000)
        val ACK_ONE = ValkeyDpopReplayStore.Durability(replicas = 1, waitMs = 300)
        val TTL: Duration = Duration.ofSeconds(365)
        val HASHER = ValkeyKeyHasher("0123456789abcdef0123456789abcdef-test-only")
    }
}
