// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.fincrime.pack

import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.CanonicalJson
import java.security.PublicKey
import java.time.Instant
import java.util.Base64

/** A serializable, content-addressed publisher envelope. */
data class SignedCountShadowEpoch(val epoch: CountShadowEpoch, val signature: String) {
    /** Optional ML-DSA-87 half over the same signing input (ADR-0403 D2); absent on legacy envelopes. */
    var mlDsaSignature: String? = null
        private set

    constructor(epoch: CountShadowEpoch, signature: String, mlDsaSignature: String?) : this(epoch, signature) {
        if (mlDsaSignature != null) {
            require(mlDsaSignature.length == ML_DSA_BASE64_LENGTH && PQ_SIGNATURE.matches(mlDsaSignature)) {
                "invalid encoded shadow publisher ML-DSA signature"
            }
            require(Base64.getEncoder().encodeToString(Base64.getDecoder().decode(mlDsaSignature)) == mlDsaSignature) {
                "shadow publisher ML-DSA signature must use canonical base64"
            }
        }
        this.mlDsaSignature = mlDsaSignature
    }

    operator fun component3(): String? = mlDsaSignature

    /** Keeps the original two-argument data-class copy ABI while allowing a dual-envelope copy. */
    fun copy(
        epoch: CountShadowEpoch = this.epoch,
        signature: String = this.signature,
        mlDsaSignature: String? = this.mlDsaSignature,
    ): SignedCountShadowEpoch = SignedCountShadowEpoch(epoch, signature, mlDsaSignature)

    init {
        require(signature.length == ED25519_BASE64_LENGTH && SIGNATURE.matches(signature)) {
            "invalid encoded shadow publisher signature"
        }
        require(Base64.getEncoder().encodeToString(signatureBytes()) == signature) {
            "shadow publisher signature must use canonical base64"
        }
    }

    override fun equals(other: Any?): Boolean = other is SignedCountShadowEpoch &&
        epoch == other.epoch &&
        signature == other.signature &&
        mlDsaSignature == other.mlDsaSignature

    override fun hashCode(): Int = 31 * (31 * epoch.hashCode() + signature.hashCode()) + mlDsaSignature.hashCode()

    override fun toString(): String =
        "SignedCountShadowEpoch(epoch=$epoch, signature=$signature, mlDsaSignature=$mlDsaSignature)"

    fun signatureBytes(): ByteArray = Base64.getDecoder().decode(signature)

    fun mlDsaSignatureBytes(): ByteArray? = mlDsaSignature?.let { Base64.getDecoder().decode(it) }

    // A legacy envelope keeps its exact v1 digest; the ML-DSA half joins the digest only when present.
    val digest: String get() = AuditChain.sha256Hex(
        CanonicalJson.write(
            buildMap {
                put("kind", "openbank.fincrime.signed-count-shadow-epoch.v1")
                put("epoch", Base64.getEncoder().encodeToString(epoch.signingInput()))
                put("signature", signature)
                if (mlDsaSignature != null) put("mlDsaSignature", mlDsaSignature)
            },
        ),
    )

    private companion object {
        const val ED25519_BASE64_LENGTH = 88
        val SIGNATURE = Regex("[A-Za-z0-9+/]{86}==")

        // ML-DSA-87 signatures are 4627 bytes: 1542 full base64 groups plus a final byte padded with '=='.
        const val ML_DSA_BASE64_LENGTH = 6172
        val PQ_SIGNATURE = Regex("[A-Za-z0-9+/]{6169}[AQgw]==")
    }
}

data class RecordedCountShadowEpoch(
    val domain: PackDomain,
    val previousNumber: Long?,
    val envelope: SignedCountShadowEpoch,
    val recordedAt: Instant,
) {
    init {
        val epoch = envelope.epoch
        require(epoch.number == Math.incrementExact(previousNumber ?: 0)) { "invalid shadow epoch sequence" }
        require(epoch.proposedBy != epoch.approvedBy && epoch.replay.evaluatedCases > 0) {
            "shadow ledger requires independent approval and nonzero evidence"
        }
        val approvedBeforeRecord = epoch.proposedAt <= epoch.approvedAt && epoch.approvedAt <= recordedAt
        require(approvedBeforeRecord && recordedAt <= epoch.effectiveAt) {
            "shadow ledger must record publication after approval and before effect"
        }
    }
}

enum class CountShadowAppendOutcome { APPENDED, REPLAYED, CONFLICT }

/** A durable per-domain append ledger. Implementations must check the expected head atomically. */
interface CountShadowEpochStore {
    suspend fun latest(domain: PackDomain): RecordedCountShadowEpoch?

    suspend fun recorded(domain: PackDomain, number: Long): RecordedCountShadowEpoch?

    suspend fun effectiveAt(domain: PackDomain, at: Instant): RecordedCountShadowEpoch?

    /** A retry may replay the exact envelope. A proposal ID cannot publish a different epoch. */
    suspend fun append(record: RecordedCountShadowEpoch): CountShadowAppendOutcome
}

/**
 * Source artifacts and current independent approvals are resolved outside the publisher.
 *
 * ML-DSA rollout (ADR-0403 D3), in this order:
 * 1. Release and deploy this verifier to EVERY replica before any publisher dual-signs. An empty
 *    [mlDsaKeys] fails CLOSED on dual envelopes, so deployment alone is not sufficient.
 * 2. Provision the matching ML-DSA-87 trust on every replica and verify a dual test envelope there.
 *    Only then may a publisher emit dual rows.
 * 3. Start dual publication under a FRESH signer keyId (or an equivalently explicit versioned cutover),
 *    never under a keyId that has classical-only history. Set [requiresMlDsa] true ONLY for that fresh
 *    keyId/version. Historical classical-only keyIds stay readable throughout their retention period.
 * 4. Every pin re-verifies. Keep retired classical and ML-DSA keys in their trust maps for as long as
 *    the corresponding historical rows must remain readable; removing either key makes those rows fail.
 */
interface CountShadowTrust {
    fun keys(): Map<String, PublicKey>

    /** Trusted ML-DSA-87 publisher keys by signer key id (ADR-0403). Empty until a deployment supplies them. */
    fun mlDsaKeys(): Map<String, PublicKey> = emptyMap()

    /** When true for [keyId], an envelope without an ML-DSA half is rejected (D3 step 3). */
    fun requiresMlDsa(keyId: String): Boolean = false

    suspend fun compiledPack(domain: PackDomain, reference: PackRef): CompiledCountPack?

    suspend fun approvedReplay(epoch: CountShadowEpoch, domain: PackDomain): CountShadowReplayEvidence?
}

/** Publishes and loads SHADOW pins without reaching the service's live decisions. */
class CountShadowEpochLedger(private val store: CountShadowEpochStore, private val trust: CountShadowTrust) {
    suspend fun publish(
        domain: PackDomain,
        signed: SignedCountShadowEpoch,
        expectedHead: Long?,
        at: Instant,
    ): CountShadowAppendOutcome {
        val epoch = signed.epoch
        val recorded = store.recorded(domain, epoch.number)
        if (recorded != null) {
            require(recorded.domain == domain) { "the shadow store returned another domain" }
            return if (recorded.envelope ==
                signed
            ) {
                CountShadowAppendOutcome.REPLAYED
            } else {
                CountShadowAppendOutcome.CONFLICT
            }
        }
        require(epoch.approvedAt <= at && epoch.effectiveAt >= at) { "a shadow publication cannot be backdated" }
        verified(domain, signed, epoch.effectiveAt)
        val previous = store.latest(domain)
        if (previous != null) require(previous.domain == domain) { "the shadow store returned another domain" }
        if (previous?.envelope?.epoch?.number != expectedHead) return CountShadowAppendOutcome.CONFLICT
        require(epoch.number == Math.incrementExact(expectedHead ?: 0)) { "shadow epochs must advance exactly once" }
        if (previous != null) {
            val last = previous.envelope.epoch
            require(epoch.effectiveAt > last.effectiveAt && epoch.replay.baseline == last.replay.candidate) {
                "the next shadow epoch must advance time and start from the current artifact"
            }
        }
        return store.append(RecordedCountShadowEpoch(domain, expectedHead, signed, at))
    }

    suspend fun pin(domain: PackDomain, at: Instant): PinnedCountShadowEpoch? {
        val current = store.effectiveAt(domain, at) ?: return null
        require(current.domain == domain && current.envelope.epoch.effectiveAt <= at) {
            "the shadow store returned an unrelated or future epoch"
        }
        return verified(domain, current.envelope, at)
    }

    private suspend fun verified(
        domain: PackDomain,
        signed: SignedCountShadowEpoch,
        at: Instant,
    ): PinnedCountShadowEpoch {
        val epoch = signed.epoch
        val pack = requireNotNull(trust.compiledPack(domain, epoch.replay.candidate)) {
            "the exact approved shadow pack is unavailable"
        }
        require(pack.domain == domain) { "the shadow pack belongs to another domain" }
        val replay = requireNotNull(trust.approvedReplay(epoch, domain)) {
            "the exact shadow proposal approval is unavailable"
        }
        return PinnedCountShadowEpoch.verify(
            epoch = epoch,
            signature = signed.signatureBytes(),
            pack = pack,
            replay = replay,
            trustedKeys = trust.keys(),
            at = at,
            mlDsaSignature = signed.mlDsaSignatureBytes(),
            trustedMlDsaKeys = trust.mlDsaKeys(),
            mlDsaRequired = trust.requiresMlDsa(epoch.signerKeyId),
        ) { approved, approvedDomain ->
            approved == epoch && approvedDomain == domain
        }
    }
}
