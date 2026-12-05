// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.security

import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * Every negative case below is the [valid] fixture with exactly ONE field changed, and [valid] itself
 * must return VALID. So each check is load-bearing: delete it and its test returns VALID (or a
 * different result) instead of the one asserted.
 */
class DpopProofVerifierTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val token = "Kz~8mXK1EalYznwH-LC-1fBAo.4Ljp~zsPE_NeO.gxU"
    private val jkt = "0ZcOCORZNYy-DWpqq30jZyJGHTN0d2HglBV3uiguA4I"

    private val valid = DpopProof(
        typ = "dpop+jwt",
        alg = "ES256",
        jwkThumbprint = jkt,
        jwkHasPrivateMaterial = false,
        signatureValid = true,
        htm = "GET",
        htu = "https://resource.example.org/protectedresource",
        iat = now,
        jti = "e1j3V_bKic8-LAEB",
        ath = "fUHyO2r2Z3DZ53EsNrWBb0xWXoaNy59IiKCAqksmQEo",
    )

    private val request = DpopRequest(
        dpopHeaderValues = listOf("proof"),
        method = "GET",
        requestUri = "https://resource.example.org/protectedresource?x=1#f",
        accessToken = token,
        boundJkt = jkt,
    )

    private class RecordingStore : DpopReplayStore {
        val seen = mutableSetOf<String>()
        var calls = 0

        override suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant): ReplayClaim {
            calls++
            return if (seen.add("$jkt:$jti")) ReplayClaim.FIRST_USE else ReplayClaim.REPLAYED
        }
    }

    private fun run(
        proof: DpopProof? = valid,
        req: DpopRequest = request,
        at: Instant = now,
        store: DpopReplayStore = RecordingStore(),
    ): DpopResult = runBlocking { DpopProofVerifier({ proof }, store).verify(req, at) }

    @Test
    fun `known-positive proof is VALID`() {
        assertThat(run()).isEqualTo(DpopResult.VALID)
    }

    @Test
    fun `RFC 9449 section 7_1 ath vector`() {
        assertThat(DpopProofVerifier.accessTokenHash(token)).isEqualTo("fUHyO2r2Z3DZ53EsNrWBb0xWXoaNy59IiKCAqksmQEo")
    }

    @Test
    fun `MISSING_PROOF when no DPoP header`() {
        assertThat(run(req = request.copy(dpopHeaderValues = emptyList()))).isEqualTo(DpopResult.MISSING_PROOF)
        assertThat(run(req = request.copy(dpopHeaderValues = listOf(" ")))).isEqualTo(DpopResult.MISSING_PROOF)
    }

    @Test
    fun `MALFORMED when unparsable, duplicated, wrong typ, no thumbprint or no jti`() {
        assertThat(run(proof = null)).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(req = request.copy(dpopHeaderValues = listOf("a", "b")))).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(proof = valid.copy(typ = "JWT"))).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(proof = valid.copy(typ = null))).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(proof = valid.copy(jwkThumbprint = null))).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(proof = valid.copy(jti = null))).isEqualTo(DpopResult.MALFORMED)
        assertThat(run(proof = valid.copy(jti = "x".repeat(257)))).isEqualTo(DpopResult.MALFORMED)
    }

    @Test
    fun `ALG_NOT_ALLOWED for none, HMAC, RS256 and absent alg`() {
        listOf("none", "HS256", "RS256", "ES384", null).forEach {
            assertThat(
                run(proof = valid.copy(alg = it)),
            ).describedAs("alg=%s", it).isEqualTo(DpopResult.ALG_NOT_ALLOWED)
        }
        listOf("EdDSA", "PS256").forEach {
            assertThat(run(proof = valid.copy(alg = it))).describedAs("alg=%s", it).isEqualTo(DpopResult.VALID)
        }
    }

    @Test
    fun `PRIVATE_KEY_IN_JWK`() {
        assertThat(run(proof = valid.copy(jwkHasPrivateMaterial = true))).isEqualTo(DpopResult.PRIVATE_KEY_IN_JWK)
    }

    @Test
    fun `BAD_SIGNATURE`() {
        assertThat(run(proof = valid.copy(signatureValid = false))).isEqualTo(DpopResult.BAD_SIGNATURE)
    }

    @Test
    fun `HTM_MISMATCH including case and absence`() {
        assertThat(run(proof = valid.copy(htm = "POST"))).isEqualTo(DpopResult.HTM_MISMATCH)
        assertThat(run(proof = valid.copy(htm = "get"))).isEqualTo(DpopResult.HTM_MISMATCH)
        assertThat(run(proof = valid.copy(htm = null))).isEqualTo(DpopResult.HTM_MISMATCH)
    }

    @Test
    fun `HTU_MISMATCH on path, host, scheme, absence and a non-http request URI`() {
        assertThat(
            run(proof = valid.copy(htu = "https://resource.example.org/other")),
        ).isEqualTo(DpopResult.HTU_MISMATCH)
        assertThat(
            run(proof = valid.copy(htu = "https://evil.example.org/protectedresource")),
        ).isEqualTo(DpopResult.HTU_MISMATCH)
        assertThat(
            run(proof = valid.copy(htu = "http://resource.example.org/protectedresource")),
        ).isEqualTo(DpopResult.HTU_MISMATCH)
        assertThat(run(proof = valid.copy(htu = null))).isEqualTo(DpopResult.HTU_MISMATCH)
        assertThat(run(proof = valid.copy(htu = "not a uri"))).isEqualTo(DpopResult.HTU_MISMATCH)
        assertThat(run(req = request.copy(requestUri = "/protectedresource"))).isEqualTo(DpopResult.HTU_MISMATCH)
    }

    @Test
    fun `htu normalisation ignores query, fragment, default port and host case`() {
        val variants = listOf(
            "https://RESOURCE.example.org:443/protectedresource",
            "HTTPS://resource.example.org/protectedresource?a=b",
            "https://resource.example.org/./protectedresource#frag",
        )
        variants.forEach { assertThat(run(proof = valid.copy(htu = it))).describedAs(it).isEqualTo(DpopResult.VALID) }
        assertThat(DpopProofVerifier.normaliseHtu("https://h.example:8443")).isEqualTo("https://h.example:8443/")
        assertThat(DpopProofVerifier.normaliseHtu("https://user@h.example/")).isNull()
    }

    @Test
    fun `IAT_OUT_OF_WINDOW at both edges, inclusive inside`() {
        assertThat(run(proof = valid.copy(iat = now.plusSeconds(61)))).isEqualTo(DpopResult.IAT_OUT_OF_WINDOW)
        assertThat(run(proof = valid.copy(iat = now.minusSeconds(301)))).isEqualTo(DpopResult.IAT_OUT_OF_WINDOW)
        assertThat(run(proof = valid.copy(iat = null))).isEqualTo(DpopResult.IAT_OUT_OF_WINDOW)
        assertThat(run(proof = valid.copy(iat = now.plusSeconds(60)))).isEqualTo(DpopResult.VALID)
        assertThat(run(proof = valid.copy(iat = now.minusSeconds(300)))).isEqualTo(DpopResult.VALID)
    }

    @Test
    fun `ATH_MISMATCH for another token, absent ath and blank token`() {
        assertThat(run(req = request.copy(accessToken = "other-token"))).isEqualTo(DpopResult.ATH_MISMATCH)
        assertThat(run(proof = valid.copy(ath = null))).isEqualTo(DpopResult.ATH_MISMATCH)
        assertThat(run(req = request.copy(accessToken = ""))).isEqualTo(DpopResult.ATH_MISMATCH)
    }

    @Test
    fun `JKT_MISMATCH for another key and for a token without cnf_jkt`() {
        assertThat(run(req = request.copy(boundJkt = "AAAA" + jkt.drop(4)))).isEqualTo(DpopResult.JKT_MISMATCH)
        assertThat(run(req = request.copy(boundJkt = null))).isEqualTo(DpopResult.JKT_MISMATCH)
        assertThat(run(req = request.copy(boundJkt = ""))).isEqualTo(DpopResult.JKT_MISMATCH)
    }

    @Test
    fun `REPLAYED on second use, and a rejected proof never consumes its jti`() {
        val store = RecordingStore()
        assertThat(run(proof = valid.copy(htm = "POST"), store = store)).isEqualTo(DpopResult.HTM_MISMATCH)
        assertThat(store.calls).isZero()
        assertThat(run(store = store)).isEqualTo(DpopResult.VALID)
        assertThat(run(store = store)).isEqualTo(DpopResult.REPLAYED)
    }

    @Test
    fun `replay TTL covers the whole acceptance window`() {
        var ttl: Duration? = null
        runBlocking {
            DpopProofVerifier({ valid }, { _, _, t, _ ->
                ttl = t
                ReplayClaim.FIRST_USE
            }).verify(request, now)
        }
        assertThat(ttl).isEqualTo(Duration.ofSeconds(365))
    }

    @Test
    fun `RATE_LIMITED for a key over its quota, distinct from REPLAY_STORE_UNAVAILABLE`() {
        val overQuota = DpopReplayStore { _, _, _, _ -> ReplayClaim.QUOTA_EXCEEDED }
        assertThat(run(store = overQuota)).isEqualTo(DpopResult.RATE_LIMITED)
    }

    @Test
    fun `REPLAY_STORE_UNAVAILABLE is distinct from REPLAYED`() {
        val down = DpopReplayStore { _, _, _, _ -> ReplayClaim.UNAVAILABLE }
        assertThat(run(store = down)).isEqualTo(DpopResult.REPLAY_STORE_UNAVAILABLE)
    }

    @Test
    fun `a parser that throws reads as MALFORMED, cancellation still propagates`() {
        val store = RecordingStore()
        val throwing = DpopProofParser { error("parser defect") }
        assertThat(
            runBlocking {
                DpopProofVerifier(throwing, store).verify(request, now)
            },
        ).isEqualTo(DpopResult.MALFORMED)
        val cancelling = DpopProofParser { throw kotlin.coroutines.cancellation.CancellationException("stop") }
        assertThatThrownBy { runBlocking { DpopProofVerifier(cancelling, store).verify(request, now) } }
            .isInstanceOf(kotlin.coroutines.cancellation.CancellationException::class.java)
        assertThat(store.calls).isZero()
    }

    @Test
    fun `htu percent-encoding is normalised per RFC 3986 section 6_2_2`() {
        assertThat(DpopProofVerifier.normaliseHtu("https://h.example/a%7eb%2fc%2Fd%41"))
            .isEqualTo("https://h.example/a~b%2Fc%2FdA")
        assertThat(DpopProofVerifier.normaliseHtu("https://h.example/bad%zz")).isNull()
        assertThat(DpopProofVerifier.normaliseHtu("https://h.example/trunc%4")).isNull()
        assertThat(
            run(proof = valid.copy(htu = "https://resource.example.org/protected%72esource")),
        ).isEqualTo(DpopResult.VALID)
    }

    @Test
    fun `non-ASCII host is not comparable`() {
        assertThat(DpopProofVerifier.normaliseHtu("https://bänk.example/x")).isNull()
    }

    @Test
    fun `policy rejects nonsense windows`() {
        assertThatThrownBy { DpopPolicy(maxAge = Duration.ZERO) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            DpopPolicy(futureSkew = Duration.ofSeconds(-1))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `check is stateless - a bound proof touches no replay store until claim`() {
        val store = RecordingStore()
        val verifier = DpopProofVerifier({ valid }, store)
        val checked = verifier.check(request, now)
        assertThat(checked).isEqualTo(DpopCheck.Bound(jkt, checkNotNull(valid.jti), checkNotNull(valid.iat)))
        assertThat(store.calls).isZero()
        runBlocking {
            assertThat(verifier.claim(checked as DpopCheck.Bound, now)).isEqualTo(DpopResult.VALID)
            assertThat(verifier.claim(checked, now)).isEqualTo(DpopResult.REPLAYED)
        }
        assertThat(store.calls).isEqualTo(2)
    }

    @Test
    fun `check rejects exactly what verify rejects, without a store call`() {
        val store = RecordingStore()
        val verifier = DpopProofVerifier({ valid.copy(signatureValid = false) }, store)
        assertThat(verifier.check(request, now)).isEqualTo(DpopCheck.Rejected(DpopResult.BAD_SIGNATURE))
        assertThat(verifier.check(request.copy(dpopHeaderValues = emptyList()), now))
            .isEqualTo(DpopCheck.Rejected(DpopResult.MISSING_PROOF))
        assertThat(store.calls).isZero()
    }

    @Test
    fun `isReplayed peeks without claiming - false before the claim, true after`() {
        val store = object : DpopReplayStore {
            val seen = mutableSetOf<String>()

            override suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant) =
                if (seen.add("$jkt:$jti")) ReplayClaim.FIRST_USE else ReplayClaim.REPLAYED

            override suspend fun isUsed(jkt: String, jti: String, now: Instant) = "$jkt:$jti" in seen
        }
        val verifier = DpopProofVerifier({ valid }, store)
        val bound = verifier.check(request, now) as DpopCheck.Bound
        runBlocking {
            assertThat(verifier.isReplayed(bound, now)).isFalse()
            assertThat(verifier.isReplayed(bound, now)).isFalse()
            assertThat(store.seen).isEmpty()
            assertThat(verifier.claim(bound, now)).isEqualTo(DpopResult.VALID)
            assertThat(verifier.isReplayed(bound, now)).isTrue()
        }
    }

    @Test
    fun `a store without a peek never reports replayed - claim stays the authority`() {
        val verifier = DpopProofVerifier({ valid }, RecordingStore())
        val bound = verifier.check(request, now) as DpopCheck.Bound
        runBlocking {
            verifier.claim(bound, now)
            assertThat(verifier.isReplayed(bound, now)).isFalse()
            assertThat(verifier.claim(bound, now)).isEqualTo(DpopResult.REPLAYED)
        }
    }

    /** A store that forgets: its memory began at [epoch]; it honours the fence the way Valkey does. */
    private class FencedStore(private val epoch: Instant) : DpopReplayStore {
        var fences = 0

        override suspend fun firstUse(jkt: String, jti: String, ttl: Duration, now: Instant) = ReplayClaim.FIRST_USE

        override suspend fun firstUse(
            jkt: String,
            jti: String,
            ttl: Duration,
            now: Instant,
            fence: DpopReplayStore.EpochFence,
        ): ReplayClaim {
            fences++
            lastNonce = fence.nonce
            val fresh = fence.iat.isAfter(epoch.plus(fence.futureSkew)) || fence.nonce == CURRENT_NONCE
            return if (fresh) ReplayClaim.FIRST_USE else ReplayClaim.STALE_EPOCH
        }

        var lastNonce: String? = null

        override suspend fun epochNonce(jkt: String, now: Instant) = CURRENT_NONCE

        companion object {
            const val CURRENT_NONCE = "e1.current"
        }
    }

    @Test
    fun `inside the fence a proof with the store's current nonce is admitted, and the challenge carries it`() {
        val forgetful = FencedStore(now.minusSeconds(30))
        val verifier = DpopProofVerifier({ valid.copy(nonce = FencedStore.CURRENT_NONCE) }, forgetful)
        runBlocking {
            assertThat(verifier.verify(request, now)).isEqualTo(DpopResult.VALID)
            assertThat(forgetful.lastNonce).isEqualTo(FencedStore.CURRENT_NONCE)
            val bound = DpopProofVerifier({ valid }, forgetful).check(request, now) as DpopCheck.Bound
            assertThat(DpopProofVerifier({ valid }, forgetful).freshnessNonce(bound, now))
                .isEqualTo(FencedStore.CURRENT_NONCE)
        }
    }

    @Test
    fun `the claim passes the proof iat and the policy skew to the store's epoch fence`() {
        // valid.iat == now; the store forgot everything at now - 30 s, inside the 60 s default skew.
        val forgetful = FencedStore(now.minusSeconds(30))
        assertThat(run(store = forgetful)).isEqualTo(DpopResult.USE_NONCE)
        assertThat(forgetful.fences).isEqualTo(1)
        // An epoch older than iat - skew does not refuse it.
        assertThat(run(store = FencedStore(now.minusSeconds(61)))).isEqualTo(DpopResult.VALID)
    }

    @Test
    fun `a store without a fence keeps the old behaviour`() {
        assertThat(run(store = RecordingStore())).isEqualTo(DpopResult.VALID)
    }
}
