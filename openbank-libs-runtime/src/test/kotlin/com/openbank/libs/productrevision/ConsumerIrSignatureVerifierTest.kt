// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

/** ADR-0403 D5 consumer side (#18533): accepted classical keys plus the ML-DSA-87 half policy. */
class ConsumerIrSignatureVerifierTest {

    private val legacy = HmacIrSigner(SECRET, LEGACY)
    private val v2 = HmacIrSigner(SECRET, V2)
    private val mlDsa = LocalMlDsaIrSigner(ML_DSA)

    private fun verifier() = ConsumerIrSignatureVerifier(
        classicalByKeyId = mapOf(LEGACY to legacy, V2 to v2),
        trustedMlDsaKeys = mapOf(ML_DSA to mlDsa.publicKey),
        dualRequiredKeyIds = setOf(V2),
        classicalOnlyKeyIds = setOf(LEGACY),
    )

    @Test
    fun `legacy key without an ML-DSA half stays valid classical-only`() {
        assertThat(verifier().verdict(ID, legacy.sign(ID), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
    }

    @Test
    fun `dual-required key with a valid ML-DSA half is valid dual`() {
        assertThat(verifier().verdict(ID, v2.sign(ID), mlDsa.signMlDsa(ID))).isEqualTo(DualIrVerdict.VALID_DUAL)
    }

    @Test
    fun `dual-required key without an ML-DSA half is a downgrade and invalid`() {
        assertThat(verifier().verdict(ID, v2.sign(ID), null))
            .isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_KEY_MARKER)
        assertThat(verifier().verify(ID, v2.sign(ID))).isFalse()
    }

    @Test
    fun `tampered ML-DSA half is invalid even though the classical half verifies`() {
        val half = mlDsa.signMlDsa(ID)
        val raw = Base64.getDecoder().decode(half.signature).also { it[10] = (it[10].toInt() xor 1).toByte() }
        val tampered = half.copy(signature = Base64.getEncoder().encodeToString(raw))
        assertThat(verifier().verdict(ID, v2.sign(ID), tampered)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
        // A half over ANOTHER revision is just as invalid here.
        assertThat(verifier().verdict(ID, v2.sign(ID), mlDsa.signMlDsa(OTHER)))
            .isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
    }

    @Test
    fun `ML-DSA half under an untrusted key is invalid`() {
        val rogue = LocalMlDsaIrSigner(ML_DSA).signMlDsa(ID)
        assertThat(verifier().verdict(ID, v2.sign(ID), rogue)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
        val unknownId = LocalMlDsaIrSigner("other-ml-dsa").signMlDsa(ID)
        assertThat(verifier().verdict(ID, v2.sign(ID), unknownId)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_UNTRUSTED)
    }

    @Test
    fun `unknown classical key id is invalid, never routed to an accepted key`() {
        val unknown = HmacIrSigner(SECRET, "product-ir-rogue")
        assertThat(verifier().verdict(ID, unknown.sign(ID), null)).isEqualTo(DualIrVerdict.BROKEN_CLASSICAL)
        // Same bytes relabelled with an accepted key id: HMAC binds nothing to the id, Transit would; still
        // the label must be one the consumer accepts.
        assertThat(verifier().verdict(ID, unknown.sign(ID), mlDsa.signMlDsa(ID)))
            .isEqualTo(DualIrVerdict.BROKEN_CLASSICAL)
    }

    @Test
    fun `once a product was seen dual, a later legacy-key revision without a half is invalid`() {
        val v = verifier()
        assertThat(v.verdict(LATER, legacy.sign(LATER), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
        assertThat(v.verdict(ID, v2.sign(ID), mlDsa.signMlDsa(ID))).isEqualTo(DualIrVerdict.VALID_DUAL)
        assertThat(v.verdict(LATER, legacy.sign(LATER), null)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_CUTOVER)
    }

    @Test
    fun `a fresh verifier seeded from the store remembers the cutover, and seeding never raises it`() {
        val v = verifier()
        v.seedCutover(ID.productCode, 1)
        v.seedCutover(ID.productCode, 9)
        assertThat(v.verdict(LATER, legacy.sign(LATER), null)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_CUTOVER)
        // The first dual revision's own number and other products are unaffected.
        assertThat(v.verdict(ID, legacy.sign(ID), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
        val other = LATER.copy(productCode = "SAVINGS")
        assertThat(v.verdict(other, legacy.sign(other), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
    }

    @Test
    fun `an accepted key that is neither dual-required nor the legacy key is refused`() {
        val accepted = mapOf(LEGACY to legacy, V2 to v2)
        val trusted = mapOf(ML_DSA to mlDsa.publicKey)
        assertThatThrownBy { ConsumerIrSignatureVerifier(accepted, trusted, emptySet(), setOf(LEGACY)) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(V2)
        assertThatThrownBy { ConsumerIrSignatureVerifier(mapOf(LEGACY to legacy)) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(LEGACY)
    }

    @Test
    fun `trusted ML-DSA keys without a dual-required key are refused, even for a declared classical-only key`() {
        assertThatThrownBy {
            ConsumerIrSignatureVerifier(mapOf(V2 to v2), mapOf(ML_DSA to mlDsa.publicKey), emptySet(), setOf(V2))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("no accepted key id is dual-required")
    }

    @Test
    fun `a key that is both dual-required and classical-only is refused`() {
        assertThatThrownBy {
            ConsumerIrSignatureVerifier(mapOf(V2 to v2), mapOf(ML_DSA to mlDsa.publicKey), setOf(V2), setOf(V2))
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("both dual-required and")
    }

    @Test
    fun `configuration that would silently weaken or break verification is refused`() {
        assertThatThrownBy { ConsumerIrSignatureVerifier(emptyMap()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        // Dual-required key that is not accepted.
        assertThatThrownBy {
            ConsumerIrSignatureVerifier(mapOf(LEGACY to legacy), mapOf(ML_DSA to mlDsa.publicKey), setOf(V2))
        }.isInstanceOf(IllegalArgumentException::class.java)
        // Dual-required key with no trusted ML-DSA key: every dual revision would be BROKEN.
        assertThatThrownBy { ConsumerIrSignatureVerifier(mapOf(V2 to v2), emptyMap(), setOf(V2)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `config parsing`() {
        assertThat(ConsumerIrSignatureVerifier.parseKeyIds(" a, b ,,a ")).containsExactly("a", "b")
        assertThat(ConsumerIrSignatureVerifier.parseKeyIds(null)).isEmpty()
        val b64 = Base64.getEncoder().encodeToString(mlDsa.publicKey.encoded)
        assertThat(ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys("$ML_DSA:$b64")).containsOnlyKeys(ML_DSA)
        assertThatThrownBy { ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys("$ML_DSA:$b64,$ML_DSA:$b64") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys("nokey") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `copy() drops the ML-DSA half, and only a dual-required key then refuses`() {
        val copy = SignedRevisionCopy("{}", ID, v2.sign(ID), mlDsa.signMlDsa(ID))
        assertThat(copy.mlDsa).isNotNull
        assertThat(copy.copy().mlDsa).isNull()
        assertThat(SignedRevisionCopy("{}", ID, v2.sign(ID)).mlDsa).isNull()
        // Without the half, verify() cannot see a bad one under the classical-only key; verdict() does.
        val bad = mlDsa.signMlDsa(OTHER)
        assertThat(verifier().verdict(ID, legacy.sign(ID), bad)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
        assertThat(verifier().verify(ID, legacy.sign(ID))).isTrue()
        assertThat(verifier().verify(ID, v2.sign(ID))).isFalse()
    }

    @Test
    fun `the loader enforces the copy's ML-DSA half through a consumer verifier`() {
        val json = checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
            .readBytes().toString(Charsets.UTF_8)
        val ir = com.openbank.libs.product.ir.ProductIrParser.parse(json)
        val pin = RevisionIdentity(ir.productCode, ID.revisionId, 1, ir.irVersion, ir.revisionHash)
        fun load(copy: SignedRevisionCopy) = PinnedRevisionLoader({ copy }, verifier()).load(pin)

        assertThat(load(SignedRevisionCopy(json, pin, legacy.sign(pin))).productCode).isEqualTo(ir.productCode)
        assertThat(load(SignedRevisionCopy(json, pin, v2.sign(pin), mlDsa.signMlDsa(pin))).productCode)
            .isEqualTo(ir.productCode)
        assertThatThrownBy { load(SignedRevisionCopy(json, pin, v2.sign(pin))) }
            .isInstanceOf(PinnedRevisionUnavailableException::class.java)
            .extracting { (it as PinnedRevisionUnavailableException).outcome }
            .isEqualTo(RevisionLoadOutcome.SIGNATURE_INVALID)
        assertThatThrownBy { load(SignedRevisionCopy(json, pin, v2.sign(pin), mlDsa.signMlDsa(ID))) }
            .isInstanceOf(PinnedRevisionUnavailableException::class.java)
    }

    private companion object {
        const val LEGACY = "product-ir-publish"
        const val V2 = "product-ir-publish-v2"
        const val ML_DSA = "product-ir-publish-ml-dsa"
        val SECRET = "consumer-verifier-test-secret-0123".toByteArray()
        val HASH = "a".repeat(64)
        val ID = RevisionIdentity("CURRENT", UUID.fromString("00000000-0000-0000-0000-000000000001"), 1, 1, HASH)
        val OTHER = RevisionIdentity("CURRENT", UUID.fromString("00000000-0000-0000-0000-000000000009"), 1, 1, HASH)
        val LATER = RevisionIdentity("CURRENT", UUID.fromString("00000000-0000-0000-0000-000000000002"), 2, 1, HASH)
    }
}
