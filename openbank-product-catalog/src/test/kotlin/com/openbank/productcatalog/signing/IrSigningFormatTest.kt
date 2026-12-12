// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.signing

import com.openbank.libs.productrevision.IrMlDsa87
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.productcatalog.infrastructure.signing.IrSignerProducer
import com.openbank.productcatalog.infrastructure.signing.IrSigningFormat
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.Optional
import java.util.UUID

/** ADR-0403 D5: the dual format is refused at boot unless every precondition holds. */
class IrSigningFormatTest {

    private val mlDsa87 = Base64.getEncoder().encodeToString(IrMlDsa87.generateKeyPair().public.encoded)

    private fun validate(
        format: String = "dual",
        mode: String = "openbao",
        keyId: String = "product-ir-publish-v2",
        marker: Set<String> = setOf("product-ir-publish-v2"),
        legacy: Set<String> = setOf("product-ir-publish"),
        publicKey: String? = mlDsa87,
    ) = IrSigningFormat.validate(format, mode, keyId, marker, legacy, publicKey)

    @Test
    fun `classical is the default and needs nothing, dual with every precondition boots`() {
        assertThat(IrSigningFormat.parse(IrSigningFormat.DEFAULT)).isEqualTo("classical")
        IrSigningFormat.validate("classical", "disabled", "product-ir-publish", emptySet(), emptySet(), null)
        validate()
        validate(mode = "hmac", publicKey = null)
        assertThatThrownBy { IrSigningFormat.parse("ml-dsa") }.hasMessageContaining("must be one of")
    }

    @Test
    fun `dual is refused with signing disabled`() {
        assertThatThrownBy { validate(mode = "disabled") }.hasMessageContaining("disabled")
    }

    @Test
    fun `dual is refused unless the classical key is the dual-required key marker`() {
        assertThatThrownBy { validate(marker = emptySet()) }.hasMessageContaining("key marker")
    }

    @Test
    fun `dual is refused on a legacy classical key`() {
        assertThatThrownBy {
            validate(keyId = "product-ir-publish", marker = setOf("product-ir-publish"))
        }.hasMessageContaining("FRESH")
    }

    @Test
    fun `dual under openbao is refused without, or with a non ML-DSA-87, configured public key`() {
        assertThatThrownBy { validate(publicKey = null) }.hasMessageContaining("ml-dsa.public-key")
        val mlDsa65 = Base64.getEncoder().encodeToString(
            KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair().public.encoded,
        )
        assertThatThrownBy { validate(publicKey = mlDsa65) }.hasMessageContaining("ML-DSA-87")
    }

    @Test
    fun `the producer builds no ML-DSA signer under classical, and a self-verifying one under dual hmac`() {
        assertThat(producer("classical").irMlDsaSigning().signer).isNull()
        val signer = producer("dual").irMlDsaSigning().signer
        assertThat(signer).isInstanceOf(LocalMlDsaIrSigner::class.java)
        val identity = RevisionIdentity("SAV-FIXED", UUID.randomUUID(), 1, 1, "a".repeat(64))
        val half = signer!!.signMlDsa(identity)
        assertThat(half.keyId).isEqualTo("product-ir-publish-ml-dsa")
        val publicKey = (signer as LocalMlDsaIrSigner).publicKey
        assertThat(IrMlDsa87.verifies(publicKey, identity.signingInput(), half.signature)).isTrue()
    }

    private fun producer(format: String) = IrSignerProducer(
        mode = "hmac",
        keyId = "product-ir-publish-v2",
        hmacSecret = Optional.of("unit-test-secret-not-for-production"),
        baoAddress = "https://openbao.example.invalid:8200",
        transitMount = "transit",
        role = "product-catalog-ir-signing",
        saTokenPath = "/nonexistent",
        caFile = Optional.empty(),
        format = format,
        mlDsaKeyId = "product-ir-publish-ml-dsa",
        mlDsaPublicKey = Optional.empty(),
    )
}
