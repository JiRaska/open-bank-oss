// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.CatalogRevisionMismatchException
import com.openbank.account.infrastructure.client.RestCatalogRevisionIrPort
import com.openbank.account.infrastructure.shadow.IrVerificationKeys
import com.openbank.account.infrastructure.shadow.ProductShadowWiring
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import io.mockk.mockk
import io.quarkus.runtime.Startup
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Base64
import java.util.Optional
import java.util.UUID

/**
 * ADR-0403 D5 consumer side (#18533): account accepts the legacy AND the v2 classical key, and a revision
 * signed under the dual-required v2 key verifies only with a valid ML-DSA-87 half. Driven through the
 * service's own wiring (config parsing) and catalog port (wire parsing), then the shared loader.
 */
class IrDualSignatureConsumerTest {

    private val ir = ShadowFixtures.CURRENT_ACCOUNT
    private val parsed = ProductIrParser.parse(ir)
    private val revisionId = "a8d4bdf3-73e7-46e4-a48d-9ebd869b9081"
    private val pin =
        RevisionIdentity(parsed.productCode, UUID.fromString(revisionId), 7, parsed.irVersion, parsed.revisionHash)

    private val legacy = HmacIrSigner(SECRET.toByteArray(), LEGACY)
    private val v2 = HmacIrSigner(SECRET.toByteArray(), V2)
    private val mlDsa = LocalMlDsaIrSigner(ML_DSA)
    private val port = RestCatalogRevisionIrPort(mockk(relaxed = true))
    private val mapper = ObjectMapper()

    private fun wiring(
        accepted: String? = "$LEGACY,$V2",
        dualRequired: String? = V2,
        trusted: String? = "$ML_DSA:${Base64.getEncoder().encodeToString(mlDsa.publicKey.encoded)}",
        keyId: String = LEGACY,
        legacyIds: String? = LEGACY,
    ) = ProductShadowWiring(
        mode = "hmac",
        keys = IrVerificationKeys(
            keyId = keyId,
            acceptedKeyIds = Optional.ofNullable(accepted),
            dualRequiredKeyIds = Optional.ofNullable(dualRequired),
            mlDsaTrustedKeys = Optional.ofNullable(trusted),
            legacyKeyIds = Optional.ofNullable(legacyIds),
        ),
        hmacSecret = Optional.of(SECRET),
        baoAddress = "https://openbao.invalid:8203",
        role = "unused",
        saTokenPath = "/nonexistent",
        caFile = Optional.empty(),
    )

    private fun body(sig: IrSignature, half: MlDsaIrSignature?, halfKeyOnly: Boolean = false): String {
        val irSignature = linkedMapOf<String, Any>(
            "revisionHash" to pin.revisionHash,
            "keyId" to sig.keyId,
            "algorithm" to sig.algorithm,
            "signature" to sig.signature,
        )
        half?.let {
            irSignature["mlDsaKeyId"] = it.keyId
            if (!halfKeyOnly) irSignature["mlDsaSignature"] = it.signature
        }
        return mapper.writeValueAsString(
            mapOf(
                "id" to revisionId,
                "number" to 7,
                "state" to "PUBLISHED",
                "content" to mapOf("behaviour" to mapper.readTree(ir)),
                "irSignature" to irSignature,
            ),
        )
    }

    /** What the service does: parse the catalog body, keep the copy, load it through the verifier its wiring built. */
    private fun load(sig: IrSignature, half: MlDsaIrSignature?, w: ProductShadowWiring = wiring()) {
        val stored = port.parse(revisionId, body(sig, half))
        val copy = SignedRevisionCopy(stored.irJson!!, pin, stored.signature!!, stored.mlDsa)
        PinnedRevisionLoader({ copy }, checkNotNull(w.strictVerifier(io.quarkus.runtime.LaunchMode.TEST))).load(pin)
    }

    private fun refused(call: () -> Unit) {
        assertThatThrownBy { call() }
            .isInstanceOf(PinnedRevisionUnavailableException::class.java)
            .extracting { (it as PinnedRevisionUnavailableException).outcome }
            .isEqualTo(RevisionLoadOutcome.SIGNATURE_INVALID)
    }

    @Test
    fun `legacy-key revision without an ML-DSA half stays valid`() {
        load(legacy.sign(pin), null)
        // Unchanged default: no new config = the single key-id, classical only.
        load(legacy.sign(pin), null, wiring(accepted = null, dualRequired = null, trusted = null))
    }

    @Test
    fun `v2-key revision with a valid ML-DSA half is valid`() {
        val stored = port.parse(revisionId, body(v2.sign(pin), mlDsa.signMlDsa(pin)))
        assertThat(stored.mlDsa?.keyId).isEqualTo(ML_DSA)
        load(v2.sign(pin), mlDsa.signMlDsa(pin))
    }

    @Test
    fun `v2-key revision with a tampered ML-DSA half is refused`() {
        val half = mlDsa.signMlDsa(pin)
        val raw = Base64.getDecoder().decode(half.signature).also { it[0] = (it[0].toInt() xor 1).toByte() }
        refused { load(v2.sign(pin), half.copy(signature = Base64.getEncoder().encodeToString(raw))) }
        // A genuine half from an untrusted ML-DSA key under the trusted id.
        refused { load(v2.sign(pin), LocalMlDsaIrSigner(ML_DSA).signMlDsa(pin)) }
    }

    @Test
    fun `v2-key revision without its ML-DSA half is a downgrade and refused`() {
        refused { load(v2.sign(pin), null) }
    }

    @Test
    fun `unknown classical key is refused, and v2 is refused until it is accepted`() {
        refused { load(HmacIrSigner(SECRET.toByteArray(), "product-ir-rogue").sign(pin), mlDsa.signMlDsa(pin)) }
        refused {
            load(v2.sign(pin), mlDsa.signMlDsa(pin), wiring(accepted = null, dualRequired = null, trusted = null))
        }
    }

    @Test
    fun `a half-present ML-DSA pair is refused before anything is stored`() {
        assertThatThrownBy { port.parse(revisionId, body(v2.sign(pin), mlDsa.signMlDsa(pin), halfKeyOnly = true)) }
            .isInstanceOf(CatalogRevisionMismatchException::class.java)
    }

    @Test
    fun `dual-required key without a trusted ML-DSA key is a configuration error`() {
        assertThatThrownBy { wiring(trusted = null).strictVerifier(io.quarkus.runtime.LaunchMode.TEST) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun refusesToStart(call: () -> Unit) {
        assertThatThrownBy { call() }.isInstanceOf(IllegalArgumentException::class.java)
    }

    /** One case per bad list, so each is reported on its own. */
    @ParameterizedTest(name = "dual-required-key-ids=[{0}]")
    @NullSource
    @ValueSource(strings = ["", "  ", ",", "product-ir-publish-v22", LEGACY])
    fun `an extra accepted key that is not dual-required refuses to start`(dualRequired: String?) {
        refusesToStart { wiring(dualRequired = dualRequired) }
        // The same without any ML-DSA trust configured.
        refusesToStart { wiring(dualRequired = dualRequired, trusted = null) }
    }

    @Test
    fun `key-id set to the v2 key with trusted ML-DSA keys but no marker refuses to start`() {
        refusesToStart { wiring(accepted = null, dualRequired = null, keyId = V2) }
        // Declaring v2 legacy does not help: trusted ML-DSA keys need a dual-required key.
        refusesToStart { wiring(accepted = null, dualRequired = null, keyId = V2, legacyIds = V2) }
    }

    @Test
    fun `key-id set to the v2 key without any ML-DSA trust refuses to start`() {
        refusesToStart { wiring(accepted = null, dualRequired = null, trusted = null, keyId = V2) }
    }

    @Test
    fun `v2 as the only key works once it is marked, and refuses a stripped revision`() {
        val w = wiring(accepted = null, keyId = V2)
        load(v2.sign(pin), mlDsa.signMlDsa(pin), w)
        refused { load(v2.sign(pin), null, w) }
    }

    /**
     * [IrVerificationKeys] is `@Startup`, so refusing in its constructor is refusing to boot. This test proves the
     * annotation only, NOT a failing application start: that needs a Quarkus profile of its own (#18722), and was
     * proven by hand by starting the application with v2 accepted and unmarked.
     */
    @Test
    fun `the key set is validated by an eager startup bean`() {
        assertThat(IrVerificationKeys::class.java.isAnnotationPresent(Startup::class.java)).isTrue()
    }

    private companion object {
        const val LEGACY = "product-ir-publish"
        const val V2 = "product-ir-publish-v2"
        const val ML_DSA = "product-ir-publish-ml-dsa"
        const val SECRET = "test-only-ir-signing-secret-not-for-production"
    }
}
