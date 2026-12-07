// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.customer

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.security.DpopReplayStore
import com.openbank.libs.security.ReplayClaim
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.redis.client.Response
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException

/**
 * The shared customer-channel state could not answer (Valkey down, timed out, or an unexpected
 * reply). [CustomerChannelAdmission] maps it to 503 and NEVER admits: a store that cannot say
 * "not replayed" or "within budget" is treated as having said no (ADR-0383 P4, #16590).
 */
class SharedStoreUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * One Valkey command with a bounded wait. The reply is PARSED inside the same guard, so a timeout, a
 * refused connection, a null where a value was required and a malformed reply all become
 * [SharedStoreUnavailableException] (503) — never a parse exception escaping as a 500 (review of #16791).
 */
internal class ValkeyCommands(private val redis: ReactiveRedisDataSource, private val timeout: Duration) {
    init {
        require(!timeout.isNegative && !timeout.isZero) { "shared-store timeout must be positive" }
    }

    @Suppress("TooGenericExceptionCaught", "SpreadOperator") // any client or parse failure must fail closed
    suspend fun <T> execute(command: String, vararg args: String, parse: (Response?) -> T): T = try {
        parse(redis.execute(command, *args).ifNoItem().after(timeout).fail().awaitSuspending())
    } catch (e: CancellationException) {
        throw e
    } catch (e: SharedStoreUnavailableException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (e: Throwable) {
        // Not `Exception`: the Vert.x Redis client fails a command on a dropped connection with
        // `io.vertx.redis.client.impl.types.ErrorType` (CONNECTION_CLOSED), a bare Throwable, which an
        // `Exception` catch let escape as a 500 instead of this 503 (#16617 chaos layer).
        throw SharedStoreUnavailableException("customer-channel shared store unavailable ($command)", e)
    }

    /**
     * The claim script ([ValkeyDpopReplayStore.CLAIM]) followed by `WAIT replicas waitMs` ON THE SAME
     * CONNECTION, inside one bounded guard. WAIT counts the replicas that acknowledged every write
     * THIS connection made, so on another pooled connection (no writes of its own) it would return at
     * once with the connected-replica count and prove nothing; hence
     * [ReactiveRedisDataSource.withConnection]. Returns the script's integer reply and the ack count;
     * WAIT runs only when the claim wrote (reply 1).
     */
    @Suppress("TooGenericExceptionCaught", "SpreadOperator") // any client or parse failure must fail closed
    suspend fun claimThenWait(
        args: List<String>,
        claimKey: String,
        token: String,
        replicas: Int,
        waitMs: Long,
    ): Pair<Long, Long?> = try {
        var claim: Long? = null
        var acks: Long? = null
        redis.withConnection { conn ->
            conn.execute("EVAL", *args.toTypedArray()).chain { reply ->
                // The claim script answers a bare integer; anything else is a store failure.
                claim = reply?.toLong()
                    ?: throw SharedStoreUnavailableException("customer-channel shared store gave no claim reply")
                if (claim == 1L && replicas > 0) {
                    conn.execute("WAIT", replicas.toString(), waitMs.toString()).chain { w ->
                        acks = w?.toLong()
                            ?: throw SharedStoreUnavailableException("customer-channel shared store gave no WAIT reply")
                        // Shortfall: the claim is refused (503), so un-burn the jti on the same connection
                        // and the client's retry of that proof is a first use, not REPLAYED.
                        if ((acks ?: 0) < replicas) {
                            conn.execute("EVAL", RELEASE_OWN, "1", claimKey, token).replaceWithVoid()
                        } else {
                            Uni.createFrom().voidItem()
                        }
                    }
                } else {
                    Uni.createFrom().voidItem()
                }
            }.replaceWithVoid()
        }.ifNoItem().after(timeout).fail().awaitSuspending()
        checkNotNull(claim) to acks
    } catch (e: CancellationException) {
        throw e
    } catch (e: SharedStoreUnavailableException) {
        throw e
    } catch (e: Exception) {
        throw SharedStoreUnavailableException("customer-channel shared store unavailable (claim + WAIT)", e)
    }

    /** One expiring housekeeping key across replicas. PING alone would also succeed on a read-only store. */
    fun canWrite(): Uni<Boolean> =
        Uni.createFrom().deferred { redis.execute("SET", "mcp:customer:health:replay-store", "1", "EX", "60") }
            .ifNoItem().after(timeout).fail()
            .map { it?.toString() == "OK" }
            .onFailure().recoverWithItem(false)

    /**
     * (pod clock minus store clock, high-water mark minus store clock), in seconds; null on any failure.
     * The pod time is the midpoint of the round trip, so the offset error is at most half the RTT.
     */
    fun clockSample(hwKey: String): Uni<Pair<Double, Double>?> {
        val sent = System.currentTimeMillis()
        return Uni.createFrom().deferred { redis.execute("EVAL", CLOCK_SAMPLE, "1", hwKey) }
            .ifNoItem().after(timeout).fail()
            .map { reply ->
                val received = System.currentTimeMillis()
                val storeMs = reply!!.get(0).toLong() * MS + reply.get(1).toLong() / MS
                val hwMs = reply.get(2).toString().toLong()
                val podMid = (sent + received) / 2.0
                Pair((podMid - storeMs) / MS, if (hwMs == 0L) 0.0 else (hwMs - storeMs).toDouble() / MS)
            }
            .onFailure().recoverWithNull()
    }

    companion object {
        private const val MS = 1000L

        /**
         * KEYS[1] a claim key, ARGV[1] the token THIS request wrote. Deletes only its own claim: a failed
         * or refused request must never un-burn a claim a different request legitimately made.
         */
        const val RELEASE_OWN =
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0"
        private const val CLOCK_SAMPLE =
            "local t = redis.call('TIME') local hw = redis.call('GET', KEYS[1]) or '0' return {t[1], t[2], hw}"

        /** An integer reply; anything else (null, a non-integer) is a store failure. */
        fun integer(command: String): (Response?) -> Long = { reply ->
            reply?.toLong()
                ?: throw SharedStoreUnavailableException("customer-channel shared store gave no $command reply")
        }
    }
}

/**
 * Key-name pseudonymisation (review of #16791, GDPR): the customer `sub` and the proof-key thumbprint
 * never appear in a Valkey key in clear. Each is HMAC-SHA-256'd with a deployment secret, so a key
 * dump names no customer and cannot be joined back without the secret; fixed-length hex also removes
 * any separator ambiguity between fields.
 */
class ValkeyKeyHasher(secret: String) {
    private val key: SecretKeySpec

    init {
        require(secret.toByteArray(StandardCharsets.UTF_8).size >= MIN_SECRET_BYTES) {
            "the customer-channel key HMAC secret must be at least $MIN_SECRET_BYTES bytes"
        }
        key = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), ALGORITHM)
    }

    /** Hex HMAC over the fields, each length-prefixed so no two field lists share an input. */
    fun hash(vararg fields: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        fields.forEach { f ->
            val bytes = f.toByteArray(StandardCharsets.UTF_8)
            mac.update("${bytes.size}:".toByteArray(StandardCharsets.US_ASCII))
            mac.update(bytes)
        }
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MIN_SECRET_BYTES = 32
        private const val ALGORITHM = "HmacSHA256"
    }
}

/**
 * Shared [DpopReplayStore] (ADR-0320 P2 / ADR-0383 P4): every mcp-service replica claims a
 * (`jkt`, `jti`) in the same Valkey, so a proof admitted by one pod is REPLAYED on every other one,
 * and a pod roll does not reopen the window.
 *
 * - [firstUse] is `SET key 1 NX PX ttl` — atomic: of any number of concurrent claims, across any
 *   number of pods, exactly one gets `OK`. `PX` is RELATIVE: the entry lives `ttl` from the moment
 *   Valkey writes it, so only clock RATE drift matters, not wall-clock offset.
 * - [isUsed] is `EXISTS key`, a peek that writes nothing.
 * - Fail-closed: a claim that cannot be answered (or answers anything but `OK` / null) is
 *   [ReplayClaim.UNAVAILABLE] (503); a peek that cannot be answered THROWS
 *   [SharedStoreUnavailableException] rather than returning `false`.
 * - Requires `maxmemory-policy noeviction`: an evicted entry silently reopens its replay window.
 * - No per-key quota: Valkey memory is bounded by the proof-key bucket that [CustomerChannelAdmission]
 *   spends BEFORE the claim.
 */
class ValkeyDpopReplayStore internal constructor(
    private val commands: ValkeyCommands,
    private val hasher: ValkeyKeyHasher,
    private val durability: Durability = Durability.NONE,
    /** Bound on clock drift between pods and nodes (NTP); added to every new epoch. */
    private val epochMargin: Duration = DEFAULT_EPOCH_MARGIN,
) : DpopReplayStore {
    constructor(
        redis: ReactiveRedisDataSource,
        timeout: Duration,
        hasher: ValkeyKeyHasher,
        durability: Durability = Durability.NONE,
        epochMargin: Duration = DEFAULT_EPOCH_MARGIN,
    ) : this(ValkeyCommands(redis, timeout), hasher, durability, epochMargin)

    init {
        require(!epochMargin.isNegative) { "epoch margin must not be negative" }
    }

    /**
     * How many replicas must acknowledge a claim (`WAIT`) before it counts. A BEST EFFORT on top of
     * the epoch fence, which is the guarantee: fewer acknowledgements is [ReplayClaim.UNAVAILABLE]
     * (503), never an admission. Required >= 1 in production (boot gate in [CustomerChannel]).
     */
    data class Durability(val replicas: Int, val waitMs: Long) {
        init {
            require(replicas >= 0) { "replica acks must be >= 0, was $replicas" }
            require(replicas == 0 || waitMs > 0) { "WAIT timeout must be positive, was $waitMs" }
        }

        companion object {
            val NONE = Durability(0, 0)
        }
    }

    /** Unfenced claim (no `iat` known): still SET NX + WAIT, but a failover can forget it. */
    override suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant): ReplayClaim =
        claim(jkt, jti, ttl, now, null)

    /**
     * The fenced claim, atomic in one Lua call on the primary ([CLAIM]). THE REPLAY EPOCH FENCE:
     * - The store keeps an epoch `<master_replid>|<millis>`. The replid changes on every promotion and
     *   every empty restart, so a primary that lost writes always runs a NEW epoch.
     * - A new epoch starts at `max(primary TIME, calling pod's clock, high-water mark) + margin`. The
     *   high-water mark is the latest accept time any claim recorded (replicated with the claims), so
     *   a lagging pod or primary clock cannot place the epoch before an earlier acceptance. The margin
     *   bounds inter-node drift; `MCPNodeClockDrift` alerts above it.
     * - Inside the window (`iat <= epoch + futureSkew`) a proof is admitted only with a server nonce
     *   of THIS epoch ([epochNonce], RFC 9449 §8); without one the answer is
     *   [ReplayClaim.STALE_EPOCH] and the caller challenges `use_dpop_nonce`.
     * - Every proof the old memory accepted was signed before the new epoch existed. So it carries no
     *   nonce of it, and has `iat <= accept time + skew <= epoch + skew`, and none is admitted again.
     *
     * `WAIT` stays a best effort.
     */
    override suspend fun firstUse(
        jkt: String,
        jti: String,
        ttl: Duration,
        now: Instant,
        fence: DpopReplayStore.EpochFence,
    ): ReplayClaim = claim(jkt, jti, ttl, now, fence)

    /** A nonce bound to the CURRENT epoch and to [jkt]; starts the epoch if there is none yet. */
    override suspend fun epochNonce(jkt: String, now: Instant): String? = try {
        val eid = commands.execute(
            "EVAL",
            EPOCH_ID,
            "2",
            EPOCH_KEY,
            HIGH_WATER_KEY,
            now.toEpochMilli().toString(),
            epochMargin.toMillis().toString(),
            keyVersion,
        ) { reply ->
            reply?.toString()?.takeIf(EPOCH_ID_FORMAT::matches)
                ?: throw SharedStoreUnavailableException("customer-channel shared store gave an odd epoch id")
        }
        mintNonce(jkt, eid, now)
    } catch (_: SharedStoreUnavailableException) {
        null
    }

    private suspend fun claim(
        jkt: String,
        jti: String,
        ttl: Duration,
        now: Instant,
        fence: DpopReplayStore.EpochFence?,
    ): ReplayClaim {
        val claimKey = key(jkt, jti)
        // A per-request token is the claim's value, so cleanup can prove the claim is its own.
        val token = Ids.randomId().toString()
        val args = listOf(
            CLAIM,
            "3",
            claimKey,
            EPOCH_KEY,
            HIGH_WATER_KEY,
            ttl.toMillis().coerceAtLeast(1).toString(),
            now.toEpochMilli().toString(),
            fence?.iat?.toEpochMilli()?.toString() ?: NO_FENCE,
            (fence?.futureSkew?.toMillis() ?: 0L).toString(),
            fence?.nonce?.let { nonceEpoch(it, jkt, now) } ?: "",
            epochMargin.toMillis().toString(),
            keyVersion,
            token,
        )
        return try {
            val (reply, acks) = commands.claimThenWait(args, claimKey, token, durability.replicas, durability.waitMs)
            when (reply) {
                STALE -> ReplayClaim.STALE_EPOCH
                // iat beyond the STORE clock + margin + skew: refused before it can raise anything (fail closed).
                AHEAD -> ReplayClaim.UNAVAILABLE
                0L -> ReplayClaim.REPLAYED
                1L -> if (durability.replicas > 0 && (acks ?: 0) < durability.replicas) {
                    ReplayClaim.UNAVAILABLE
                } else {
                    ReplayClaim.FIRST_USE
                }
                else -> ReplayClaim.UNAVAILABLE
            }
        } catch (_: SharedStoreUnavailableException) {
            // The claim may have been written before the failure (a WAIT or reply lost to the timeout).
            // Compare-and-delete: only if the claim still holds THIS request's token. A replay of a proof
            // another request claimed reaches here too (it timed out), and must leave that claim alone.
            // If this cleanup fails as well, the retry of THAT proof answers 401 (accepted residual).
            runCatching {
                commands.execute(
                    "EVAL",
                    ValkeyCommands.RELEASE_OWN,
                    "1",
                    claimKey,
                    token,
                    parse = ValkeyCommands.integer("EVAL"),
                )
            }
            ReplayClaim.UNAVAILABLE
        }
    }

    /** `e1.<epoch id>.<expiry s>.<mac>`, the mac binding all three to [jkt]. */
    private fun mintNonce(jkt: String, eid: String, now: Instant): String {
        val expiry = now.epochSecond + NONCE_TTL_SECONDS
        return "$NONCE_PREFIX$eid.$expiry.${hasher.hash(NONCE_CONTEXT, jkt, eid, expiry.toString())}"
    }

    /**
     * The epoch id an authentic, unexpired nonce for [jkt] carries, or null. Accepts the epoch part
     * of a composite `resource~epoch` nonce (the bound-read resource nonce shares the claim).
     */
    private fun nonceEpoch(nonce: String, jkt: String, now: Instant): String? {
        val part = nonce.split(NONCE_SEPARATOR).firstOrNull { it.startsWith(NONCE_PREFIX) } ?: return null
        val fields = part.removePrefix(NONCE_PREFIX).split('.')
        if (fields.size != NONCE_FIELDS) return null
        val (eid, expiry, mac) = fields
        if (!EPOCH_ID_FORMAT.matches(eid)) return null
        val expires = expiry.toLongOrNull()?.takeIf { it.toString() == expiry } ?: return null
        // The upper bound tolerates a minting pod whose clock runs ahead of this one by up to the LARGEST
        // margin any pod may be configured with (a constant, not this pod's margin), so a rollout that
        // changes the margin never makes pods refuse each other's nonces. The MAC binds the expiry, so no
        // client can stretch a nonce beyond what some pod minted.
        val latest = now.epochSecond + NONCE_TTL_SECONDS + MAX_EPOCH_MARGIN_MS / MS_PER_SECOND + 1
        if (expires <= now.epochSecond || expires > latest) return null
        val expected = hasher.hash(NONCE_CONTEXT, jkt, eid, expiry)
        return eid.takeIf {
            MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), mac.toByteArray(Charsets.US_ASCII))
        }
    }

    override suspend fun isUsed(jkt: String, jti: String, now: Instant): Boolean =
        commands.execute("EXISTS", key(jkt, jti), parse = ValkeyCommands.integer("EXISTS")) > 0

    internal fun canWrite(): Uni<Boolean> = commands.canWrite()

    /**
     * Both `jkt` (a stable per-device key id) and `jti` are HMAC'd: a key dump names neither. The
     * format version is part of [keyVersion], so changing this layout starts a new epoch (claims
     * written under the old layout are fenced, not silently orphaned).
     */
    fun key(jkt: String, jti: String): String = "$KEY_PREFIX${hasher.hash(jkt)}:${hasher.hash(JTI_CONTEXT, jti)}"

    /**
     * Binds the epoch to the key-HMAC secret and the key layout. Rotating the secret, or changing the
     * layout, makes every existing epoch unrecognised, so the next claim starts a new one. Claims
     * hashed under the old secret can no longer be looked up, and they are fenced rather than replayable.
     */
    internal val keyVersion: String = hasher.hash(KEY_VERSION_CONTEXT, KEY_FORMAT_VERSION).take(KEY_VERSION_HEX)

    /**
     * One clock sample for the fence's assumption, for the health probe: this pod's offset from the
     * store's clock (pod minus store, round-trip midpoint), and how far the high-water mark leads the
     * store's clock. Null when the store cannot answer.
     */
    internal fun clockSample(): Uni<Pair<Double, Double>?> = commands.clockSample(HIGH_WATER_KEY)

    companion object {
        const val KEY_PREFIX = "mcp:customer:dpop:"

        /** `<master_replid>|<epoch millis>`; no TTL (noeviction keeps it). */
        const val EPOCH_KEY = "mcp:customer:dpop-epoch"

        /** Latest accept time (millis) any claim recorded; no TTL. */
        const val HIGH_WATER_KEY = "mcp:customer:dpop-hw"
        val DEFAULT_EPOCH_MARGIN: Duration = Duration.ofSeconds(5)
        const val NONCE_PREFIX = "e1."
        const val NONCE_SEPARATOR = "~"
        const val NONCE_TTL_SECONDS = 60L
        private const val NONCE_FIELDS = 3
        private const val NONCE_CONTEXT = "mcp-epoch-nonce/v1"
        private const val STALE = -1L
        private const val AHEAD = -2L
        private const val JTI_CONTEXT = "jti"
        private const val KEY_VERSION_CONTEXT = "mcp-replay-key-version"

        /** Bump when [key]'s layout changes: v2 = HMAC'd jti. */
        private const val KEY_FORMAT_VERSION = "2"
        private const val KEY_VERSION_HEX = 16

        /** The fence's drift bound is enforced at boot: below this the clock alert cannot protect it. */
        const val MIN_EPOCH_MARGIN_MS = 2_500L
        private const val MS_PER_SECOND = 1_000L

        /** Above this, every failover becomes a needless long refusal window for non-nonce clients. */
        const val MAX_EPOCH_MARGIN_MS = 30_000L
        private const val NO_FENCE = "none"
        private val EPOCH_ID_FORMAT = Regex("^[0-9a-f]{40}$")

        /**
         * Shared by both scripts. KEYS[2] epoch, KEYS[3] high-water; ARGV[2] pod now ms, ARGV[6] margin ms
         * (EPOCH_ID maps them to its own ARGV via the locals below). Leaves `epoch` (ms) and `eid`
         * (sha1 of the epoch string) set. TIME and INFO are readable from a script; on a replica every
         * write fails (READONLY), which the caller answers 503.
         */
        @Suppress("LongParameterList")
        private fun prelude(nowArg: String, marginArg: String, kvArg: String, epochKey: String, hwKey: String) =
            "local t = redis.call('TIME') " +
                "local srv = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) " +
                "local margin = tonumber($marginArg) " +
                // A pod clock counts only up to the store clock + margin: a fast pod cannot ratchet anything.
                "local podnow = math.min(tonumber($nowArg), srv + margin) " +
                "local info = redis.call('INFO', 'replication') " +
                "local id = string.match(info, 'master_replid:(%w+)') " +
                "local cur = redis.call('GET', $epochKey) " +
                "local epoch = nil local estr = nil " +
                "if cur then local cid, ce, ckv = string.match(cur, '^(%w+)|(%d+)|(%w+)$') " +
                "if cid == id and ckv == $kvArg then epoch = tonumber(ce) estr = cur end end " +
                "if not epoch then " +
                "local hw = tonumber(redis.call('GET', $hwKey) or '0') " +
                // Two margins: one for the clock of the node that accepted, one for this node's clock.
                "epoch = math.max(srv, podnow, hw) + 2 * margin " +
                "estr = id .. '|' .. string.format('%d', epoch) .. '|' .. $kvArg " +
                "redis.call('SET', $epochKey, estr) end " +
                "local eid = redis.sha1hex(estr) "

        /**
         * KEYS[1] epoch, KEYS[2] high-water; ARGV[1] pod now ms, ARGV[2] margin ms, ARGV[3] key version.
         * Returns the epoch id.
         */
        val EPOCH_ID = prelude("ARGV[1]", "ARGV[2]", "ARGV[3]", "KEYS[1]", "KEYS[2]") + "return eid"

        /**
         * KEYS[1] claim, KEYS[2] epoch, KEYS[3] high-water; ARGV[1] ttl ms, ARGV[2] pod now ms, ARGV[3] iat
         * ms or 'none', ARGV[4] future skew ms, ARGV[5] verified nonce epoch id or '', ARGV[6] margin ms,
         * ARGV[7] key version, ARGV[8] this request's claim token (the claim's value).
         * Returns -1 (inside the fence, no current-epoch nonce), 0 replayed, 1 claimed; a claim raises
         * the high-water mark to its accept time.
         */
        val CLAIM = prelude("ARGV[2]", "ARGV[6]", "ARGV[7]", "KEYS[2]", "KEYS[3]") +
            // No proof is admitted with an iat the STORE clock could not have accepted, so every admitted
            // iat is at most (accept time on the store clock) + margin + skew, which the epoch covers.
            "if ARGV[3] ~= 'none' and tonumber(ARGV[3]) > srv + margin + tonumber(ARGV[4]) then return -2 end " +
            "if ARGV[3] ~= 'none' and tonumber(ARGV[3]) <= epoch + tonumber(ARGV[4]) and ARGV[5] ~= eid then " +
            "return -1 end " +
            "if redis.call('SET', KEYS[1], ARGV[8], 'NX', 'PX', ARGV[1]) then " +
            "local acc = math.max(srv, podnow) " +
            "local hw = tonumber(redis.call('GET', KEYS[3]) or '0') " +
            "if acc > hw then redis.call('SET', KEYS[3], string.format('%d', acc)) end " +
            "return 1 end " +
            "return 0"
    }
}

/**
 * The ADR-0383 D5.3 budgets on a SHARED fixed window per key (Valkey), so N replicas give a caller
 * N × nothing extra. Same budgets and window shapes as the in-process [McpRateLimiter][
 * com.openbank.mcp.infrastructure.ratelimit.McpRateLimiter]: proof key and (subject, client) get a
 * minute AND a day window, the per-client cap is minute-only.
 *
 * One window is one Lua call — `INCR` then, on the first hit, `PEXPIRE` — so a counter can never be
 * left without a TTL. Every failure is [SharedStoreUnavailableException] (503), never "allowed".
 * Subject and proof key are HMAC'd ([ValkeyKeyHasher]); the client id is a public allowlist entry.
 */
class ValkeyCustomerThrottles internal constructor(
    private val commands: ValkeyCommands,
    private val limits: Limits,
    private val clock: Clock,
    private val hasher: ValkeyKeyHasher,
) : CustomerChannelAdmission.Throttles {
    constructor(
        redis: ReactiveRedisDataSource,
        timeout: Duration,
        limits: Limits,
        clock: Clock,
        hasher: ValkeyKeyHasher,
    ) :
        this(ValkeyCommands(redis, timeout), limits, clock, hasher)

    data class Limits(val perMinute: Int, val perDay: Int, val sharedPerMinute: Int, val enabled: Boolean = true)

    override suspend fun proofKey(thumbprint: String): String? =
        windows("jkt:${hasher.hash(thumbprint)}", limits.perMinute, limits.perDay)

    override suspend fun client(clientId: String): String? =
        windows("client:${hasher.hash(clientId)}", limits.sharedPerMinute, null)

    override suspend fun subject(subject: String, clientId: String): String? =
        windows("subject:${hasher.hash(subject, clientId)}", limits.perMinute, limits.perDay)

    private suspend fun windows(key: String, perMinute: Int, perDay: Int?): String? {
        if (!limits.enabled) return null
        val now = clock.instant().epochSecond
        val minute = hit("$KEY_PREFIX$key:m:${now / MINUTE}", MINUTE)
        if (minute > perMinute) return BURST
        if (perDay != null && hit("$KEY_PREFIX$key:d:${now / DAY}", DAY) > perDay) return DAILY
        return null
    }

    private suspend fun hit(key: String, windowSeconds: Long): Long {
        val ttlMs = (windowSeconds + GRACE_SECONDS) * MILLIS
        return commands.execute(
            "EVAL",
            INCR_WITH_TTL,
            "1",
            key,
            ttlMs.toString(),
            parse = ValkeyCommands.integer("EVAL"),
        )
    }

    companion object {
        const val KEY_PREFIX = "mcp:customer:rl:"
        private const val MINUTE = 60L
        private const val DAY = 86_400L
        private const val GRACE_SECONDS = 10L
        private const val MILLIS = 1000L
        private const val BURST = "rate limit exceeded"
        private const val DAILY = "daily call budget exhausted"

        /** Atomic: the counter and its expiry are set in one server-side step. */
        const val INCR_WITH_TTL =
            "local c = redis.call('INCR', KEYS[1]) " +
                "if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end " +
                "return c"
    }
}
