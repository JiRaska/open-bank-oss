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
 * A lost claim is produced by DETACHING the replica before the primary admits it. A paused replica
 * still applies the buffered stream on unpause, so pausing does not lose it (measured: the first draft
 * of the control test then saw REPLAYED, not a second admission).
 *
 * Guard-removal proofs (PR evidence): dropping the epoch comparison from CLAIM makes the
 * fenced-replay tests red (the lost proof is admitted again); with [NO_WAIT]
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

    private fun node(alias: String, vararg replicaOf: String): GenericContainer<*> = GenericContainer(image)
        .withNetwork(network)
        .withNetworkAliases(alias)
        .withExposedPorts(PORT)
        .withCommand(
            *arrayOf("valkey-server", "--requirepass", PASSWORD, "--masterauth", PASSWORD),
            *arrayOf("--save", "", "--appendonly", "no"),
            *replicaOf,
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

    private fun awaitLinkUp(node: GenericContainer<*>): Unit = runBlocking {
        val conn = ds(node)
        repeat(LINK_POLLS) {
            val info = conn.execute("INFO", "replication").awaitSuspending().toString()
            if (info.contains("master_link_status:up")) return@runBlocking
            delay(POLL_MS)
        }
        error("replica link never came up")
    }

    /** What Sentinel does on failover: the old primary is gone and the replica becomes the primary. */
    private fun failover(): Unit = runBlocking {
        primary.stop()
        ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
    }

    private fun docker() = DockerClientFactory.instance().client()

    @Test
    fun `a claim the replica acknowledged survives failover - the replay is refused`(): Unit = runBlocking {
        val jti = newJti()
        assertThat(store(primary).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)

        failover()

        assertThat(store(replica).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.REPLAYED)
    }

    @Test
    fun `a claim no replica acknowledged is refused, not admitted, and its retry is not REPLAYED`(): Unit =
        runBlocking {
            val jti = newJti()
            docker().pauseContainerCmd(replica.containerId).exec()
            try {
                assertThat(store(primary).firstUse(JKT, jti, TTL, Instant.now()))
                    .isEqualTo(ReplayClaim.UNAVAILABLE)
            } finally {
                docker().unpauseContainerCmd(replica.containerId).exec()
            }
            awaitLinkUp(replica)
            // The refused claim was un-burned (DEL on the same connection), so the client's retry of the
            // SAME proof is a first use, not a 401 REPLAYED.
            assertThat(store(primary).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `control - without WAIT a lagging replica forgets the claim and the proof is admitted twice`(): Unit =
        runBlocking {
            val jti = newJti()
            ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
            val first = store(primary, NO_WAIT).firstUse(JKT, jti, TTL, Instant.now())
            primary.stop()

            assertThat(first).isEqualTo(ReplayClaim.FIRST_USE)
            assertThat(store(replica, NO_WAIT).firstUse(JKT, jti, TTL, Instant.now()))
                .`as`("the window WAIT exists to close")
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `primary down - claims fail closed until promotion, then recover once a replica is back`(): Unit = runBlocking {
        val before = newJti()
        val old = store(primary)
        assertThat(old.firstUse(JKT, before, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)

        primary.stop()
        assertThat(old.firstUse(JKT, newJti(), TTL, Instant.now()))
            .`as`("primary gone, nothing promoted yet")
            .isEqualTo(ReplayClaim.UNAVAILABLE)

        ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
        val promoted = store(replica)
        assertThat(promoted.firstUse(JKT, before, TTL, Instant.now())).isEqualTo(ReplayClaim.REPLAYED)
        assertThat(promoted.firstUse(JKT, newJti(), TTL, Instant.now()))
            .`as`("promoted, but no replica to acknowledge yet")
            .isEqualTo(ReplayClaim.UNAVAILABLE)

        val rejoined = node("rejoined", "--replicaof", "replica", "$PORT").also {
            it.start()
            extra += it
        }
        awaitLinkUp(rejoined)
        assertThat(promoted.firstUse(JKT, newJti(), TTL, Instant.now()))
            .isEqualTo(ReplayClaim.FIRST_USE)
    }

    private fun fence(iat: Instant, nonce: String? = null) = EpochFence(iat, SKEW, nonce)

    private suspend fun ValkeyDpopReplayStore.fenced(jti: String, f: EpochFence) =
        firstUse(JKT, jti, TTL, Instant.now(), f)

    private fun newJti() = UUID.randomUUID().toString()

    /** Lose the claim: replica paused, primary admits without WAIT, primary dies, replica promoted. */
    /**
     * A long-running store: its epoch began long ago (`<replid>|0`), so a fresh proof is not inside
     * the fence before the failover. The epoch key replicates to the replica.
     */
    private suspend fun seedAncientEpoch(node: GenericContainer<*>) {
        val conn = ds(node)
        val info = conn.execute("INFO", "replication").awaitSuspending().toString()
        val id = checkNotNull(Regex("master_replid:(\\w+)").find(info)).groupValues[1]
        val kv = store(node).keyVersion
        conn.execute("SET", ValkeyDpopReplayStore.EPOCH_KEY, "$id|0|$kv").awaitSuspending()
        conn.execute("WAIT", "1", "2000").awaitSuspending()
    }

    /**
     * Lose the claim for real: the replica is detached (promoted) BEFORE the primary admits the proof,
     * so it can never receive it. Pausing the replica container instead is not a loss, because the
     * replication stream already in its socket buffer is applied on unpause.
     */
    private suspend fun admitThenFailOver(jti: String, iat: Instant, podNow: Instant = Instant.now()): ReplayClaim {
        seedAncientEpoch(primary)
        ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
        val first = store(primary, NO_WAIT).firstUse(JKT, jti, TTL, podNow, fence(iat))
        primary.stop()
        return first
    }

    @Test
    fun `nonce - inside the fence a fresh proof is challenged, then admitted with the current-epoch nonce`(): Unit =
        runBlocking {
            val old = newJti()
            val iat = Instant.now()
            val staleNonce = store(primary).epochNonce(JKT, Instant.now())
            assertThat(admitThenFailOver(old, iat)).isEqualTo(ReplayClaim.FIRST_USE)
            val promoted = store(replica, NO_WAIT)

            // A fresh proof, minted right after the failover, without a nonce: challenged, not refused outright.
            val fresh = newJti()
            assertThat(promoted.fenced(fresh, fence(Instant.now()))).isEqualTo(ReplayClaim.STALE_EPOCH)
            val nonce = checkNotNull(promoted.epochNonce(JKT, Instant.now()))
            // The client retries with the nonce: admitted at once, no outage.
            assertThat(promoted.fenced(newJti(), fence(Instant.now(), nonce)))
                .isEqualTo(ReplayClaim.FIRST_USE)

            // The lost proof cannot carry a current-epoch nonce: refused bare, with a nonce of the OLD
            // epoch, with a forged nonce, and with a nonce minted for another key.
            assertThat(promoted.fenced(old, fence(iat))).isEqualTo(ReplayClaim.STALE_EPOCH)
            assertThat(promoted.fenced(old, fence(iat, staleNonce)))
                .isEqualTo(ReplayClaim.STALE_EPOCH)
            val forged = nonce.substringBeforeLast('.') + "." + "0".repeat(64)
            assertThat(promoted.fenced(old, fence(iat, forged))).isEqualTo(ReplayClaim.STALE_EPOCH)
            val otherKey = checkNotNull(promoted.epochNonce("another-jkt", Instant.now()))
            assertThat(promoted.fenced(old, fence(iat, otherKey))).isEqualTo(ReplayClaim.STALE_EPOCH)
        }

    @Test
    fun `clock - a pod 30 s behind cannot place the new epoch before the old acceptance`(): Unit = runBlocking {
        val jti = newJti()
        val iat = Instant.now()
        assertThat(admitThenFailOver(jti, iat)).isEqualTo(ReplayClaim.FIRST_USE)
        val lagging = Instant.now().minusSeconds(LAG_SECONDS)

        // The first claim after the failover comes from the lagging pod and starts the epoch.
        assertThat(store(replica, NO_WAIT).firstUse(JKT, jti, TTL, lagging, fence(iat)))
            .`as`("epoch = max(primary TIME, pod clock, high-water) + margin, never the lagging clock alone")
            .isEqualTo(ReplayClaim.STALE_EPOCH)
    }

    @Test
    fun `clock - a fast pod cannot ratchet the high-water mark or the next epoch beyond the clamp`(): Unit =
        runBlocking {
            seedAncientEpoch(primary)
            val fast = Instant.now().plusSeconds(LAG_SECONDS)
            // A fast pod (+30 s) admits an honest proof (iat = real now): accepted, but the high-water mark
            // it records is clamped to the store clock + margin.
            assertThat(store(primary).firstUse(JKT, newJti(), TTL, fast, fence(Instant.now())))
                .isEqualTo(ReplayClaim.FIRST_USE)
            val lead = checkNotNull(store(primary).clockSample().awaitSuspending()).second
            assertThat(lead)
                .`as`("high-water lead over the store clock")
                .isLessThanOrEqualTo(MARGIN.toMillis() / 1000.0)
            failover()
            // The next epoch is store clock + 2 margins, not +30 s: a fresh proof gets through right after.
            val promoted = store(replica, NO_WAIT)
            assertThat(promoted.fenced(newJti(), fence(Instant.now()))).isEqualTo(ReplayClaim.STALE_EPOCH)
            delay(SKEW.toMillis() + 2 * MARGIN.toMillis() + FRESH_MARGIN_MS)
            assertThat(promoted.fenced(newJti(), fence(Instant.now())))
                .`as`("a +30 s pod must not push the epoch 30 s ahead")
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `clock - a claim lost from a fast pod is still fenced, and an iat beyond the store clock is refused`(): Unit =
        runBlocking {
            val jti = newJti()
            val iat = Instant.now()
            assertThat(admitThenFailOver(jti, iat, podNow = Instant.now().plusSeconds(LAG_SECONDS)))
                .isEqualTo(ReplayClaim.FIRST_USE)
            assertThat(store(replica, NO_WAIT).fenced(jti, fence(iat))).isEqualTo(ReplayClaim.STALE_EPOCH)
            // A proof dated beyond store clock + margin + skew is refused outright: no pod can admit it.
            val farFuture = Instant.now().plusSeconds(LAG_SECONDS)
            assertThat(store(replica, NO_WAIT).fenced(newJti(), fence(farFuture))).isEqualTo(ReplayClaim.UNAVAILABLE)
        }

    @Test
    fun `fence - a proof the old primary admitted but never replicated is refused on the promoted replica`(): Unit =
        runBlocking {
            // The replica first receives the primary's epoch key, so it is NOT empty when promoted:
            // only the master_replid binding can tell it that its memory is incomplete. (A proof dated
            // ahead of the store clock + margin + skew is refused outright, so a long-running epoch is
            // seeded rather than escaped with a future iat.)
            seedAncientEpoch(primary)
            val jti = newJti()
            val iat = Instant.now()
            // The replica is cut off BEFORE the claim, so it truly never receives it (no WAIT either).
            ds(replica).execute("REPLICAOF", "NO", "ONE").awaitSuspending()
            val first = store(primary, NO_WAIT).fenced(jti, fence(iat))
            primary.stop()
            val promoted = store(replica, NO_WAIT)

            assertThat(first).isEqualTo(ReplayClaim.FIRST_USE)
            assertThat(promoted.fenced(jti, fence(iat)))
                .`as`("the promoted node never saw the claim; the fence must still refuse it")
                .isEqualTo(ReplayClaim.STALE_EPOCH)

            // A FRESH proof (iat past the new epoch + skew) is admitted: honest clients recover.
            delay(SKEW.toMillis() + 2 * MARGIN.toMillis() + FRESH_MARGIN_MS)
            assertThat(promoted.fenced(newJti(), fence(Instant.now())))
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `fence - an emptied primary starts a new epoch and refuses every proof it could have admitted`(): Unit =
        runBlocking {
            seedAncientEpoch(primary)
            val before = store(primary, NO_WAIT)
            // Admit proofs with iat up to the accepted future skew (store clock + margin + skew bounds it).
            val start = Instant.now()
            val admitted = (1..PROPERTY_PROOFS).map { i ->
                val iat = start.plusMillis(i * STEP_MS)
                val jti = newJti()
                assertThat(before.fenced(jti, fence(iat))).isEqualTo(ReplayClaim.FIRST_USE)
                jti to iat
            }
            delay(SKEW.toMillis() + 2 * MARGIN.toMillis() + PROPERTY_PROOFS * STEP_MS)

            // The store loses everything (what an ephemeral primary's crash-restart does).
            ds(primary).execute("FLUSHALL").awaitSuspending()
            val after = store(primary, NO_WAIT)

            // Property: every proof the old memory admitted (iat <= its accept time + skew) is refused.
            admitted.forEach { (jti, iat) ->
                assertThat(after.fenced(jti, fence(iat))).isEqualTo(ReplayClaim.STALE_EPOCH)
            }
            delay(SKEW.toMillis() + 2 * MARGIN.toMillis() + FRESH_MARGIN_MS)
            assertThat(after.fenced(newJti(), fence(Instant.now())))
                .`as`("a fresh proof after epoch + skew is admitted")
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `a replay that fails mid-call never un-burns the claim another request made`(): Unit = runBlocking {
        seedAncientEpoch(primary)
        val jti = newJti()
        // A legitimately claims the proof.
        assertThat(store(primary, NO_WAIT).firstUse(JKT, jti, TTL, Instant.now())).isEqualTo(ReplayClaim.FIRST_USE)
        // B presents the SAME proof and times out: the store is frozen, so its claim script and its
        // cleanup both sit in the socket and run when the store resumes, after B has given up.
        val b = store(primary, NO_WAIT)
        docker().pauseContainerCmd(primary.containerId).exec()
        val bClaim = try {
            b.firstUse(JKT, jti, TTL, Instant.now())
        } finally {
            docker().unpauseContainerCmd(primary.containerId).exec()
        }
        assertThat(bClaim).isEqualTo(ReplayClaim.UNAVAILABLE)
        delay(FRESH_MARGIN_MS) // let the queued commands run
        // A's claim survives, so a third presentation is still a replay.
        assertThat(store(primary, NO_WAIT).firstUse(JKT, jti, TTL, Instant.now()))
            .`as`("B's cleanup must not delete A's claim")
            .isEqualTo(ReplayClaim.REPLAYED)
    }

    @Test
    fun `nonce - a nonce minted by a pod running ahead within the margin is accepted by another pod`(): Unit =
        runBlocking {
            seedAncientEpoch(primary)
            failover()
            // Two pods on the promoted store, production margin (5 s). The minting pod's clock is 2 s ahead.
            val promoted = store(replica, NO_WAIT, margin = Duration.ofSeconds(5))
            val nonce = checkNotNull(promoted.epochNonce(JKT, Instant.now().plusSeconds(2)))
            // Fresh proof inside the new epoch's fence: admitted only because the nonce verifies.
            assertThat(promoted.fenced(newJti(), fence(Instant.now(), nonce)))
                .`as`("a nonce from a pod 2 s ahead must not be rejected as too far in the future")
                .isEqualTo(ReplayClaim.FIRST_USE)
        }

    @Test
    fun `nonce - the expiry bound is the constant maximum margin, so a nonce one second past it is refused`(): Unit =
        runBlocking {
            seedAncientEpoch(primary)
            failover()
            // This pod runs the MINIMUM margin; the bound must still be TTL + the MAXIMUM margin + 1 s, so a
            // rollout that changes the margin never makes pods refuse each other's nonces.
            val pod = store(replica, NO_WAIT, margin = Duration.ofMillis(ValkeyDpopReplayStore.MIN_EPOCH_MARGIN_MS))
            val now = Instant.ofEpochSecond(Instant.now().epochSecond)
            val maxAhead = Duration.ofMillis(ValkeyDpopReplayStore.MAX_EPOCH_MARGIN_MS)
            // expiry = now + TTL + MAX + 1 s: the last accepted second.
            val edge = checkNotNull(pod.epochNonce(JKT, now.plus(maxAhead).plusSeconds(1)))
            assertThat(pod.firstUse(JKT, newJti(), TTL, now, fence(now, edge)))
                .`as`("a nonce expiring at now + TTL + max margin + 1 s is accepted")
                .isEqualTo(ReplayClaim.FIRST_USE)
            // expiry = now + TTL + MAX + 2 s: one second past the bound, refused like any invalid nonce.
            val beyond = checkNotNull(pod.epochNonce(JKT, now.plus(maxAhead).plusSeconds(2)))
            assertThat(pod.firstUse(JKT, newJti(), TTL, now, fence(now, beyond)))
                .`as`("a nonce expiring one second past the bound is refused")
                .isEqualTo(ReplayClaim.STALE_EPOCH)
        }

    private companion object {
        const val PORT = 6379
        const val PASSWORD = "failover-it-test-only"
        const val JKT = "jkt-failover"
        const val LINK_POLLS = 100
        const val POLL_MS = 100L
        val TIMEOUT: Duration = Duration.ofMillis(1000)
        val ACK_ONE = ValkeyDpopReplayStore.Durability(replicas = 1, waitMs = 300)
        val NO_WAIT = ValkeyDpopReplayStore.Durability.NONE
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
