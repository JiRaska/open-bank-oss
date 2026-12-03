// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.security

import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException

/**
 * Outcome of checking one DPoP proof (RFC 9449) against one request — ADR-0320 P2 (customer MCP channel, #16590).
 * Exactly one value is [VALID]; every other value is a rejection and the caller answers 401 with
 * `WWW-Authenticate: DPoP error="invalid_dpop_proof"` (or `invalid_token` for [JKT_MISMATCH]).
 */
enum class DpopResult {
    VALID,
    MISSING_PROOF,
    MALFORMED,
    BAD_SIGNATURE,
    ALG_NOT_ALLOWED,
    HTM_MISMATCH,
    HTU_MISMATCH,
    IAT_OUT_OF_WINDOW,
    ATH_MISMATCH,
    JKT_MISMATCH,
    REPLAYED,
    PRIVATE_KEY_IN_JWK,

    /** The replay store could not answer (global capacity or backend down): map to 503. */
    REPLAY_STORE_UNAVAILABLE,

    /** This key holds too many live proofs (the store's per-key quota): map to 429, not 503. */
    RATE_LIMITED,

    /**
     * The replay store's memory is younger than this proof could be (its epoch fence, see
     * [DpopReplayStore.EpochFence]) and the proof carries no server nonce of the CURRENT epoch. Answer
     * 401 `error="use_dpop_nonce"` with a `DPoP-Nonce` from [DpopProofVerifier.freshnessNonce] (RFC 9449
     * §8): a compliant client retries once with it, so an epoch change costs one round trip, not an outage.
     */
    USE_NONCE,
}

/**
 * Answer of a [DpopReplayStore] claim. [STALE_EPOCH]: the store's replay memory began (an empty
 * restart, a failover) after this proof could have been accepted, so it is refused as too old
 * rather than trusted as first use (see [DpopReplayStore.EpochFence]).
 */
enum class ReplayClaim { FIRST_USE, REPLAYED, QUOTA_EXCEEDED, UNAVAILABLE, STALE_EPOCH }

/**
 * A DPoP proof JWT after JOSE parsing, before any decision. Produced by a [DpopProofParser]; every
 * field is nullable because the verifier, not the parser, decides what an absent value means.
 *
 * @property signatureValid true only if the JWS signature verified with the PUBLIC key in the
 *   `jwk` header under [alg]. A parser must leave it false when [alg] is not in
 *   [DpopProofVerifier.ALLOWED_ALGORITHMS] or when [jwkHasPrivateMaterial] is true.
 * @property jwkThumbprint RFC 7638 SHA-256 thumbprint (base64url, unpadded) of the `jwk` header.
 */
data class DpopProof(
    val typ: String?,
    val alg: String?,
    val jwkThumbprint: String?,
    val jwkHasPrivateMaterial: Boolean,
    val signatureValid: Boolean,
    val htm: String?,
    val htu: String?,
    val iat: Instant?,
    val jti: String?,
    val ath: String?,
    val nonce: String? = null,
)

/** JOSE front-end port. Implementations must never throw: anything unparsable is `null`. */
fun interface DpopProofParser {
    fun parse(compactJws: String): DpopProof?
}

/**
 * `jti` replay port. Shaped for a `SET key 1 NX PX ttl` store: [firstUse] answers
 * [ReplayClaim.FIRST_USE] exactly once per (`jkt`, `jti`) while the entry is live — through
 * `now + ttl` INCLUSIVE — and [ReplayClaim.REPLAYED] after that. A key over the store's per-key
 * quota answers [ReplayClaim.QUOTA_EXCEEDED]; a store that cannot answer at all (global capacity,
 * backend down) answers [ReplayClaim.UNAVAILABLE]. Neither is ever FIRST_USE.
 *
 * Every claim writes an entry, and a per-key quota bounds one key, not many: enough distinct keys
 * fill any global cap. A per-(party, client) rate limiter MUST therefore run BEFORE the replay
 * claim (ADR-0320 P4 rate limit; the customer MCP channel's layered throttling, #16590).
 */
fun interface DpopReplayStore {
    suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant): ReplayClaim

    /**
     * Non-mutating peek: true when (`jkt`, `jti`) is already claimed and still live at [now]. Writes
     * nothing and never evicts. A store that cannot answer cheaply keeps the default `false`, which
     * only means "not known to be replayed"; [firstUse] stays the authority. Lets a caller refuse a
     * replayed proof BEFORE spending any budget on it.
     */
    suspend fun isUsed(jkt: String, jti: String, now: Instant): Boolean = false

    /**
     * [firstUse] with a REPLAY EPOCH FENCE. A store whose memory can be lost (an ephemeral or
     * replicated one: an empty restart, or a failover to a replica that missed the last writes)
     * records when its current memory began, its epoch E, and answers [ReplayClaim.STALE_EPOCH] for
     * any proof with `iat <= E + futureSkew` UNLESS it carries a server nonce issued in epoch E.
     * Every proof the store could have accepted BEFORE it lost memory was accepted at some t < E with
     * `iat <= t + futureSkew`, and was signed before E existed, so it carries no epoch-E nonce and
     * none of them can be accepted again. An honest client answers the `use_dpop_nonce` challenge
     * with one retry (RFC 9449 §8). The default ignores the fence: correct for a store that
     * never forgets (a database with durable commits, or a single process's memory whose loss also
     * loses the verifier).
     */
    suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant, fence: EpochFence): ReplayClaim =
        firstUse(jkt, jti, ttl, now)

    /**
     * The proof's `iat`, the verifier's accepted future skew, and the proof's `nonce` claim. Within the
     * fence window a store accepts the proof only if [nonce] carries a server nonce it issued in its
     * CURRENT epoch ([epochNonce]): a proof signed before the epoch began cannot carry one.
     */
    data class EpochFence(val iat: Instant, val futureSkew: Duration, val nonce: String? = null)

    /**
     * A server nonce bound to this store's current epoch and to [jkt], for a `use_dpop_nonce`
     * challenge; null when the store has no epoch fence.
     */
    suspend fun epochNonce(jkt: String, now: Instant): String? = null
}

/**
 * Freshness window for `iat`. A proof is accepted when `now - maxAge <= iat <= now + futureSkew`.
 * Replay entries are kept for `maxAge + futureSkew`, the whole span a proof can be accepted in.
 */
data class DpopPolicy(
    val futureSkew: Duration = Duration.ofSeconds(DEFAULT_SKEW_SECONDS),
    val maxAge: Duration = Duration.ofSeconds(DEFAULT_MAX_AGE_SECONDS),
) {
    init {
        require(!futureSkew.isNegative) { "futureSkew must not be negative" }
        require(!maxAge.isNegative && !maxAge.isZero) { "maxAge must be positive" }
    }

    /** `maxAge + futureSkew` plus a grace period, so an entry outlives every acceptable `iat`. */
    val replayTtl: Duration get() = maxAge.plus(futureSkew).plus(REPLAY_GRACE)

    private companion object {
        const val DEFAULT_SKEW_SECONDS = 60L
        const val DEFAULT_MAX_AGE_SECONDS = 300L
        val REPLAY_GRACE: Duration = Duration.ofSeconds(5)
    }
}

/**
 * Outcome of the STATELESS part of a proof check ([DpopProofVerifier.check]): either a rejection,
 * or a proof whose signature, request binding, freshness and `cnf.jkt` binding all hold and whose
 * `jti` has NOT been claimed yet. A caller that needs to spend a budget only on proofs bound to the
 * token (and not on junk) runs its limiter between [DpopProofVerifier.check] and
 * [DpopProofVerifier.claim].
 */
sealed interface DpopCheck {
    data class Rejected(val result: DpopResult) : DpopCheck

    /**
     * Bound to the token's key; [jkt] is the verified proof-key thumbprint (== `cnf.jkt`). Only
     * [DpopProofVerifier.check] creates one: the constructor (and `copy`) are internal, so
     * [DpopProofVerifier.claim] can never be handed a value that skipped the checks.
     */
    @ConsistentCopyVisibility
    // ABI note (replay epoch fence): `iat` was inserted as the third component, so `component3()` is now
    // the iat (it was `nonce`) and `component4()` is `nonce`. The constructor is internal, but code that
    // DESTRUCTURES a Bound (`val (jkt, jti, nonce) = bound`) silently reads the iat as its third value.
    // Read the properties by name.
    data class Bound internal constructor(
        val jkt: String,
        val jti: String,
        /** The proof's verified `iat`; feeds the replay-epoch fence of [DpopProofVerifier.claim]. */
        val iat: Instant,
        val nonce: String? = null,
    ) : DpopCheck {
        override fun toString(): String = "BoundDpopProof[redacted]"
    }
}

/**
 * The request a proof must be bound to.
 *
 * @property dpopHeaderValues every `DPoP` header value on the request; more than one is MALFORMED.
 * @property requestUri the EXTERNAL absolute URI the client called (behind a proxy, the forwarded
 *   one). Query and fragment are ignored, per RFC 9449 §4.3.
 * @property boundJkt the access token's `cnf.jkt`; null or blank never verifies.
 */
data class DpopRequest(
    val dpopHeaderValues: List<String>,
    val method: String,
    val requestUri: String,
    val accessToken: String,
    val boundJkt: String?,
)

/**
 * RFC 9449 resource-server proof check. Pure: the only I/O is the [replayStore] port and the only
 * clock is the `now` argument. Checks run cheapest-and-structural first and the replay claim runs
 * LAST, so a proof rejected for any other reason never consumes its `jti`.
 */
class DpopProofVerifier(
    private val parser: DpopProofParser,
    private val replayStore: DpopReplayStore,
    private val policy: DpopPolicy = DpopPolicy(),
) {
    /**
     * The full check: [check], then [claim] for a bound proof. CHANGED by the replay epoch fence: with a
     * store that implements [DpopReplayStore.EpochFence] it can now return [DpopResult.USE_NONCE], and a
     * caller must answer that with 401 `use_dpop_nonce` and a `DPoP-Nonce` from [freshnessNonce]. With a
     * store that keeps the defaults (no fence), it never does.
     */
    suspend fun verify(request: DpopRequest, now: Instant): DpopResult = when (val checked = check(request, now)) {
        is DpopCheck.Rejected -> checked.result
        is DpopCheck.Bound -> claim(checked, now)
    }

    /**
     * Every check EXCEPT the replay claim. Touches no state: a rejected or bound result costs the
     * replay store nothing, so this is safe to run before any budget is spent.
     */
    fun check(request: DpopRequest, now: Instant): DpopCheck {
        val values = request.dpopHeaderValues
        if (values.isEmpty() || values.all { it.isBlank() }) return DpopCheck.Rejected(DpopResult.MISSING_PROOF)
        if (values.size != 1) return DpopCheck.Rejected(DpopResult.MALFORMED)
        val proof = parseSafely(values.single().trim()) ?: return DpopCheck.Rejected(DpopResult.MALFORMED)
        val rejection = structural(proof) ?: binding(proof, request, now)
        return rejection?.let(DpopCheck::Rejected)
            ?: DpopCheck.Bound(
                checkNotNull(proof.jwkThumbprint),
                checkNotNull(proof.jti),
                checkNotNull(proof.iat),
                proof.nonce,
            )
    }

    /**
     * Non-mutating: true when this bound proof's `jti` is already claimed. Run it before spending
     * any budget, so a captured proof replayed on a victim's token costs the victim nothing. It is
     * a pre-check, not the authority: two concurrent copies of one proof can both see `false` and
     * both reach [claim], which still admits only one.
     */
    suspend fun isReplayed(bound: DpopCheck.Bound, now: Instant): Boolean =
        replayStore.isUsed(bound.jkt, bound.jti, now)

    /** The replay claim for a proof [check] bound; VALID exactly once per (`jkt`, `jti`). */
    suspend fun claim(bound: DpopCheck.Bound, now: Instant): DpopResult {
        val fence = DpopReplayStore.EpochFence(bound.iat, policy.futureSkew, bound.nonce)
        return when (replayStore.firstUse(bound.jkt, bound.jti, policy.replayTtl, now, fence)) {
            ReplayClaim.FIRST_USE -> DpopResult.VALID
            ReplayClaim.REPLAYED -> DpopResult.REPLAYED
            ReplayClaim.QUOTA_EXCEEDED -> DpopResult.RATE_LIMITED
            ReplayClaim.UNAVAILABLE -> DpopResult.REPLAY_STORE_UNAVAILABLE
            // Within the store's epoch fence and without a current-epoch nonce: challenge for one.
            ReplayClaim.STALE_EPOCH -> DpopResult.USE_NONCE
        }
    }

    /** The nonce to send with a [DpopResult.USE_NONCE] challenge; null when the store issues none. */
    suspend fun freshnessNonce(bound: DpopCheck.Bound, now: Instant): String? = replayStore.epochNonce(bound.jkt, now)

    /** A parser that throws despite its contract still fails closed; cancellation propagates. */
    @Suppress("TooGenericExceptionCaught") // deliberate: any parser defect must read as MALFORMED, never escape
    private fun parseSafely(compact: String): DpopProof? = try {
        parser.parse(compact)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun structural(proof: DpopProof): DpopResult? = when {
        proof.typ != TYP -> DpopResult.MALFORMED
        proof.alg !in ALLOWED_ALGORITHMS -> DpopResult.ALG_NOT_ALLOWED
        proof.jwkHasPrivateMaterial -> DpopResult.PRIVATE_KEY_IN_JWK
        proof.jwkThumbprint.isNullOrBlank() -> DpopResult.MALFORMED
        proof.jti.isNullOrBlank() || proof.jti.length > MAX_JTI_LENGTH -> DpopResult.MALFORMED
        !proof.signatureValid -> DpopResult.BAD_SIGNATURE
        else -> null
    }

    private fun binding(proof: DpopProof, request: DpopRequest, now: Instant): DpopResult? {
        val expectedHtu = normaliseHtu(request.requestUri)
        val iat = proof.iat
        return when {
            proof.htm == null || proof.htm != request.method -> DpopResult.HTM_MISMATCH
            expectedHtu == null || proof.htu == null || normaliseHtu(proof.htu) != expectedHtu ->
                DpopResult.HTU_MISMATCH
            iat == null || iat.isAfter(now.plus(policy.futureSkew)) || iat.isBefore(now.minus(policy.maxAge)) ->
                DpopResult.IAT_OUT_OF_WINDOW
            !constantTimeEquals(proof.ath, accessTokenHash(request.accessToken)) -> DpopResult.ATH_MISMATCH
            !constantTimeEquals(proof.jwkThumbprint, request.boundJkt) -> DpopResult.JKT_MISMATCH
            else -> null
        }
    }

    companion object {
        const val TYP = "dpop+jwt"

        /** Asymmetric only: no `none`, no HMAC (RFC 9449 §4.2). */
        val ALLOWED_ALGORITHMS: Set<String> = setOf("ES256", "EdDSA", "PS256")

        private const val MAX_JTI_LENGTH = 256
        private const val HTTP_DEFAULT_PORT = 80
        private const val HTTPS_DEFAULT_PORT = 443
        private val HTU_SCHEMES = setOf("https", "http")

        /** `ath` value for [accessToken]: base64url(SHA-256(ASCII token)), unpadded. Null if blank. */
        fun accessTokenHash(accessToken: String): String? {
            if (accessToken.isBlank()) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(accessToken.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /**
         * RFC 9449 §4.3 comparison form: absolute http(s) URI, scheme and host lower-cased, default
         * port dropped, empty path as `/`, query and fragment removed, and the path's percent-encoding
         * normalised per RFC 3986 §6.2.2 (hex upper-cased, unreserved characters decoded). Null when
         * not comparable — including a non-ASCII (IDN) host, which `java.net.URI` does not parse as a
         * server authority; a client must send the A-label (punycode) form.
         */
        fun normaliseHtu(uri: String): String? {
            val parsed = try {
                URI(uri.trim()).normalize()
            } catch (_: URISyntaxException) {
                return null
            }
            val scheme = parsed.scheme?.lowercase()
            val host = parsed.host?.lowercase()
            if (scheme !in HTU_SCHEMES || host.isNullOrEmpty() || parsed.rawUserInfo != null) return null
            val defaultPort = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
            val port = parsed.port.takeUnless { it == -1 || it == defaultPort }
            val path = normalisePercentEncoding(parsed.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/") ?: return null
            return buildString {
                append(scheme).append("://").append(host)
                if (port != null) append(':').append(port)
                append(path)
            }
        }

        private const val UNRESERVED_PUNCTUATION = "-._~"
        private const val PERCENT_TRIPLET = 3
        private const val HEX_RADIX = 16
        private const val ASCII_LIMIT = 0x80

        private fun normalisePercentEncoding(path: String): String? {
            val out = StringBuilder(path.length)
            var i = 0
            while (i < path.length) {
                val c = path[i]
                if (c != '%') {
                    out.append(c)
                    i++
                    continue
                }
                if (i + PERCENT_TRIPLET > path.length) return null
                val code = path.substring(i + 1, i + PERCENT_TRIPLET).toIntOrNull(HEX_RADIX) ?: return null
                val decoded = code.toChar()
                if (decoded.isLetterOrDigit() && code < ASCII_LIMIT || decoded in UNRESERVED_PUNCTUATION) {
                    out.append(decoded)
                } else {
                    out.append('%').append(path.substring(i + 1, i + PERCENT_TRIPLET).uppercase())
                }
                i += PERCENT_TRIPLET
            }
            return out.toString()
        }

        private fun constantTimeEquals(a: String?, b: String?): Boolean {
            if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
            return MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
        }
    }
}
