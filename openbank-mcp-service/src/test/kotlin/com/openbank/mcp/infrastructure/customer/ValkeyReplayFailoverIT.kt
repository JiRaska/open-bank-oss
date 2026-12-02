// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import com.openbank.libs.security.DpopReplayStore.EpochFence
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
 * The GUARANTEE is the replay epoch fence ([ValkeyDpopReplayStore.CLAIM]): a primary that lost writes
 * runs a new epoch (bound to its `master_replid`), and a fenced claim refuses any proof with
 * `iat <= epoch + skew`. `WAIT 1` is a best effort on top of it.
 *
 * Guard-removal proofs (PR evidence): dropping the epoch comparison from CLAIM makes the
 * fenced-replay tests red (the lost proof is admitted again); with [ValkeyDpopReplayStore.Durability.NONE]
 * and no fence the lagging-replica control admits the same proof twice; running `WAIT` on a different
 * pooled connection than the claim makes the paused-replica test red.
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

    private fun store(
        node: GenericContainer<*>,
        durability: ValkeyDpopReplayStore.Durability = ACK_ONE,
        margin: Duration = MARGIN,
    ) = ValkeyDpopReplayStore(ds(node), TIMEOUT, HASHER, durability, margin)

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

    private fun fence(iat: Instant, nonce: String? = null) = EpochFence(iat, SKEW, nonce)

    /** Lose the claim: replica paused, primary admits without WAIT, primary dies, replica promoted. */
    private suspend fun admitThenFailOver(jti: String, iat: Instant, podNow: Instant = Instant.now()): ReplayClaim {
        docker().pauseContainerCmd(replica.containerId).exec()
        val first = store(primary, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, jti, TTL, podNow, fence(iat))
        primary.stop()
        docker().unpauseContainerCmd(replica.containerId).exec()
        ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
        return first
    }

    @Test
    fun `nonce - inside the fence a fresh proof is challenged, then admitted with the current-epoch nonce`(): Unit =
        runBlocking {
            val old = UUID.randomUUID().toString()
            val iat = Instant.now()
            val staleNonce = store(primary).epochNonce(JKT, Instant.now())
            assertThat(admitThenFailOver(old, iat)).isEqualTo(ReplayClaim.FIRST_USE)
            val promoted = store(replica, ValkeyDpopReplayStore.Durability.NONE)

            // A fresh proof, minted right after the failover, without a nonce: challenged, not refused outright.
            val fresh = UUID.randomUUID().toString()
            assertThat(promoted.firstUse(JKT, fresh, TTL, Instant.now(), fence(Instant.now()))).isEqualTo(ReplayClaim.STALE_EPOCH)
            val nonce = checkNotNull(promoted.epochNonce(JKT, Instant.now()))
            // The client retries with the nonce: admitted at once, no outage.
            assertThat(promoted.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(Instant.now(), nonce)))
                .isEqualTo(ReplayClaim.FIRST_USE)

            // The lost proof cannot carry a current-epoch nonce: refused bare, with a nonce of the OLD
            // epoch, with a forged nonce, and with a nonce minted for another key.
            assertThat(promoted.firstUse(JKT, old, TTL, Instant.now(), fence(iat))).isEqualTo(ReplayClaim.STALE_EPOCH)
            assertThat(promoted.firstUse(JKT, old, TTL, Instant.now(), fence(iat, staleNonce)))
                .isEqualTo(ReplayClaim.STALE_EPOCH)
            val forged = nonce.substringBeforeLast('.') + "." + "0".repeat(64)
            assertThat(promoted.firstUse(JKT, old, TTL, Instant.now(), fence(iat, forged))).isEqualTo(ReplayClaim.STALE_EPOCH)
            val otherKey = checkNotNull(promoted.epochNonce("another-jkt", Instant.now()))
            assertThat(promoted.firstUse(JKT, old, TTL, Instant.now(), fence(iat, otherKey))).isEqualTo(ReplayClaim.STALE_EPOCH)
        }

    @Test
    fun `clock - a pod 30 s behind cannot place the new epoch before the old acceptance`(): Unit = runBlocking {
        val jti = UUID.randomUUID().toString()
        val iat = Instant.now()
        assertThat(admitThenFailOver(jti, iat)).isEqualTo(ReplayClaim.FIRST_USE)
        val lagging = Instant.now().minusSeconds(LAG_SECONDS)

        // The first claim after the failover comes from the lagging pod and starts the epoch.
        assertThat(store(replica, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, jti, TTL, lagging, fence(iat)))
            .`as`("epoch = max(primary TIME, pod clock, high-water) + margin, never the lagging clock alone")
            .isEqualTo(ReplayClaim.STALE_EPOCH)
    }

    @Test
    fun `clock - the high-water mark replicates the latest acceptance`(): Unit = runBlocking {
        // The primary accepted at a FUTURE pod time (+30 s): the replicated high-water mark carries it,
        // so a promoted replica's epoch starts after it even though TIME and the next pod clock are earlier.
        val ahead = Instant.now().plusSeconds(LAG_SECONDS)
        assertThat(store(primary).firstUse(JKT, UUID.randomUUID().toString(), TTL, ahead, fence(ahead))).isEqualTo(ReplayClaim.FIRST_USE)
        failover()
        assertThat(store(replica, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(ahead)))
            .isEqualTo(ReplayClaim.STALE_EPOCH)
    }

    @Test
    fun `fence - a proof the old primary admitted but never replicated is refused on the promoted replica`(): Unit =
        runBlocking {
            // The replica first receives the primary's epoch key, so it is NOT empty when promoted:
            // only the master_replid binding can tell it that its memory is incomplete.
            assertThat(store(primary).firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(Instant.now().plusSeconds(5))))
                .isEqualTo(ReplayClaim.FIRST_USE)
            delay(SKEW.toMillis() + MARGIN.toMillis() + FRESH_MARGIN_MS)
            val jti = UUID.randomUUID().toString()
            val iat = Instant.now()
            docker().pauseContainerCmd(replica.containerId).exec()
            // No WAIT, so the old primary admits it without any replica having it: the worst case.
            val first = store(primary, ValkeyDpopReplayStore.Durability.NONE).firstUse(JKT, jti, TTL, Instant.now(), fence(iat))
            primary.stop()
            docker().unpauseContainerCmd(replica.containerId).exec()
            ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
            val promoted = store(replica, ValkeyDpopReplayStore.Durability.NONE)

            assertThat(first).isEqualTo(ReplayClaim.FIRST_USE)
            assertThat(promoted.firstUse(JKT, jti, TTL, Instant.now(), fence(iat)))
                .`as`("the promoted node never saw the claim; the fence must still refuse it")
                .isEqualTo(ReplayClaim.STALE_EPOCH)

            // A FRESH proof (iat past the new epoch + skew) is admitted: honest clients recover.
            delay(SKEW.toMillis() + MARGIN.toMillis() + FRESH_MARGIN_MS)
            assertThat(promoted.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(Instant.now())))
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `fence - an emptied primary starts a new epoch and refuses every proof it could have admitted`(): Unit =
        runBlocking {
            val before = store(primary, ValkeyDpopReplayStore.Durability.NONE)
            // Start the epoch, then admit proofs with iat up to the accepted future skew.
            assertThat(before.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(Instant.now().plusSeconds(5))))
                .isEqualTo(ReplayClaim.FIRST_USE)
            val start = Instant.now()
            val admitted = (1..PROPERTY_PROOFS).map { i ->
                val iat = start.plus(SKEW).plusMillis(FRESH_MARGIN_MS + i * STEP_MS)
                val jti = UUID.randomUUID().toString()
                assertThat(before.firstUse(JKT, jti, TTL, Instant.now(), fence(iat))).isEqualTo(ReplayClaim.FIRST_USE)
                jti to iat
            }
            delay(SKEW.toMillis() + MARGIN.toMillis() + PROPERTY_PROOFS * STEP_MS)

            // The store loses everything (what an ephemeral primary's crash-restart does).
            ds(primary).execute("FLUSHALL").awaitSuspending()
            val after = store(primary, ValkeyDpopReplayStore.Durability.NONE)

            // Property: every proof the old memory admitted (iat <= its accept time + skew) is refused.
            admitted.forEach { (jti, iat) ->
                assertThat(after.firstUse(JKT, jti, TTL, Instant.now(), fence(iat))).isEqualTo(ReplayClaim.STALE_EPOCH)
            }
            delay(SKEW.toMillis() + MARGIN.toMillis() + FRESH_MARGIN_MS)
            assertThat(after.firstUse(JKT, UUID.randomUUID().toString(), TTL, Instant.now(), fence(Instant.now())))
                .`as`("a fresh proof after epoch + skew is admitted")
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
        val SKEW: Duration = Duration.ofSeconds(1)
        val MARGIN: Duration = Duration.ofMillis(200)
        const val LAG_SECONDS = 30L
        const val FRESH_MARGIN_MS = 300L
        const val PROPERTY_PROOFS = 20
        const val STEP_MS = 50L
        val TTL: Duration = Duration.ofSeconds(365)
        val HASHER = ValkeyKeyHasher("0123456789abcdef0123456789abcdef-test-only")
    }
}
