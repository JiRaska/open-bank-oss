// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.security.OpenBaoTokenSource
import com.openbank.libs.security.OpenBaoTransport
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID

/**
 * ADR-0403 D5: the ML-DSA-87 half of a product IR revision signature. The stub Transit signs with a
 * REAL ML-DSA-87 private key (pure, empty context, as OpenBao 2.7 `mldsa-87` does), so the local
 * verification is exercised end to end; each guard has a test that fails when the guard is removed.
 */
class IrMlDsaSigningTest {

    private val mapper = ObjectMapper()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val requests = mutableListOf<String>()

    /** What the stub's Transit key "is": the key that actually signs. */
    private var transitSigner: (ByteArray) -> ByteArray = { IrMlDsa87.sign(CUSTODY.private, it) }

    @BeforeEach
    fun start() {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val body = mapper.readTree(ex.requestBody.readBytes())
        requests += "${ex.requestURI.path} $body"
        val input = Base64.getDecoder().decode(body["input"].asText())
        val sig = Base64.getEncoder().encodeToString(transitSigner(input))
        val bytes = """{"data":{"signature":"vault:v1:$sig"}}""".toByteArray()
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun signer(trusted: java.security.PublicKey = CUSTODY.public) = OpenBaoTransitMlDsaIrSigner(
        OpenBaoTransport(
            URI.create("http://127.0.0.1:${server.address.port}/"),
            allowInsecureHttpForTests = true,
        ),
        "product-ir-publish-ml-dsa",
        OpenBaoTokenSource { "s.good" },
        trusted,
    )

    @Test
    fun `transit ML-DSA-87 half is exactly 4627 bytes, pure, and verifies under the configured key`() {
        val half = signer().signMlDsa(ID)
        assertThat(half.keyId).isEqualTo("product-ir-publish-ml-dsa")
        assertThat(Base64.getDecoder().decode(half.signature)).hasSize(IrMlDsa87.SIGNATURE_BYTES)
        assertThat(IrMlDsa87.verifies(CUSTODY.public, ID.signingInput(), half.signature)).isTrue()
        // Pure ML-DSA: no hash_algorithm, no prehash, on the one ML-DSA key.
        assertThat(requests.single()).startsWith("/v1/transit/sign/product-ir-publish-ml-dsa ")
            .doesNotContain("hash_algorithm").doesNotContain("prehashed")
        signer().bootProbe()
    }

    @Test
    fun `self-verify - a signature from another key is never returned`() {
        val other = IrMlDsa87.generateKeyPair()
        transitSigner = { IrMlDsa87.sign(other.private, it) }
        assertThatThrownBy { signer().signMlDsa(ID) }
            .isInstanceOf(IrSigningException::class.java)
            .hasMessageContaining("does not verify under the configured public key")
    }

    @Test
    fun `boot probe refuses a Transit key that is not ML-DSA-87`() {
        // An ed25519 Transit key answers with a 64-byte signature.
        transitSigner = { ByteArray(64) { 1 } }
        assertThatThrownBy { signer().bootProbe() }
            .isInstanceOf(IrSigningException::class.java)
            .hasMessageContaining("not ML-DSA-87")
    }

    @Test
    fun `exact length - a 4626-byte signature is refused before verification`() {
        transitSigner = { IrMlDsa87.sign(CUSTODY.private, it).copyOf(IrMlDsa87.SIGNATURE_BYTES - 1) }
        assertThatThrownBy { signer().signMlDsa(ID) }
            .isInstanceOf(IrSigningException::class.java)
            .hasMessageContaining("4626-byte")
        assertThat(IrMlDsa87.verifies(CUSTODY.public, ID.signingInput(), "AAAA")).isFalse()
    }

    @Test
    fun `a configured key of another parameter set or family is refused at construction`() {
        val mlDsa65 = KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair().public
        assertThatThrownBy { signer(trusted = mlDsa65) }.hasMessageContaining("ML-DSA-87")
        assertThatThrownBy { IrMlDsa87.publicKey(Base64.getEncoder().encodeToString(mlDsa65.encoded)) }
            .hasMessageContaining("ML-DSA-87")
        val ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public
        assertThatThrownBy { IrMlDsa87.publicKey(Base64.getEncoder().encodeToString(ed.encoded)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(IrMlDsa87.publicKey(Base64.getEncoder().encodeToString(CUSTODY.public.encoded)))
            .isEqualTo(CUSTODY.public)
    }

    @Test
    fun `the raw 2592-byte public key OpenBao Transit reports parses to the same key as its SPKI form`() {
        val spki = CUSTODY.public.encoded
        val raw = spki.copyOfRange(spki.size - IrMlDsa87.PUBLIC_KEY_BYTES, spki.size)
        val parsed = IrMlDsa87.publicKey(Base64.getEncoder().encodeToString(raw))
        assertThat(parsed.encoded).isEqualTo(spki)
        val half = LocalMlDsaIrSigner("k", CUSTODY).signMlDsa(ID)
        assertThat(IrMlDsa87.verifies(parsed, ID.signingInput(), half.signature)).isTrue()
    }

    // ---- DualIrSignatureVerifier -------------------------------------------------------------

    private val hmac = HmacIrSigner("0123456789abcdef0123".toByteArray(), "product-ir-publish")
    private val freshHmac = HmacIrSigner("0123456789abcdef0123".toByteArray(), "product-ir-publish-v2")
    private val local = LocalMlDsaIrSigner("product-ir-publish-ml-dsa", CUSTODY)

    private fun verifier(
        trusted: Map<String, java.security.PublicKey> = mapOf("product-ir-publish-ml-dsa" to CUSTODY.public),
        marker: Set<String> = setOf("product-ir-publish-v2"),
        cutover: IrMlDsaCutover = IrMlDsaCutover.NONE,
    ) = DualIrSignatureVerifier(
        IrSignatureVerifierPort { id, sig -> hmac.verify(id, sig) || freshHmac.verify(id, sig) },
        trusted,
        marker,
        cutover,
    )

    @Test
    fun `backward compatible - a classical-only revision on the legacy key still verifies`() {
        assertThat(verifier().verify(ID, hmac.sign(ID), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
        assertThat(DualIrSignatureVerifier(hmac, emptyMap()).verify(ID, hmac.sign(ID), null))
            .isEqualTo(DualIrVerdict.VALID_CLASSICAL)
    }

    @Test
    fun `a dual revision verifies, and its ML-DSA half does not verify for another revision`() {
        val half = local.signMlDsa(ID)
        assertThat(verifier().verify(ID, freshHmac.sign(ID), half)).isEqualTo(DualIrVerdict.VALID_DUAL)
        val other = ID.copy(revisionId = UUID.randomUUID())
        assertThat(verifier().verify(other, freshHmac.sign(other), half)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
    }

    @Test
    fun `a present but invalid ML-DSA half is BROKEN even when the classical half is valid`() {
        val forged = MlDsaIrSignature(
            "product-ir-publish-ml-dsa",
            Base64.getEncoder().encodeToString(ByteArray(IrMlDsa87.SIGNATURE_BYTES)),
        )
        assertThat(verifier().verify(ID, hmac.sign(ID), forged)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
    }

    @Test
    fun `trusted keys only from config - a half under an unconfigured key is BROKEN`() {
        val rogue = LocalMlDsaIrSigner("rogue-ml-dsa").signMlDsa(ID)
        assertThat(verifier().verify(ID, hmac.sign(ID), rogue)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_UNTRUSTED)
        // Same key id, different key: the configured key decides, not the name.
        val impostor = LocalMlDsaIrSigner("product-ir-publish-ml-dsa").signMlDsa(ID)
        assertThat(verifier().verify(ID, hmac.sign(ID), impostor)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_INVALID)
    }

    @Test
    fun `key marker - a classical-only signature under a dual-required key is BROKEN`() {
        assertThat(verifier().verify(ID, freshHmac.sign(ID), null))
            .isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_KEY_MARKER)
    }

    @Test
    fun `cutover - after the first dual revision, a later classical-only revision is BROKEN`() {
        val cutover = ObservedIrMlDsaCutover()
        val v2 = ID.copy(revisionNumber = 2, revisionId = UUID.randomUUID())
        val v3 = ID.copy(revisionNumber = 3, revisionId = UUID.randomUUID())
        val v = verifier(cutover = cutover)
        assertThat(v.verify(v2, freshHmac.sign(v2), local.signMlDsa(v2))).isEqualTo(DualIrVerdict.VALID_DUAL)
        cutover.observeDual(v2)
        // Legacy key, so the key marker does not fire: only the data-derived rule catches it.
        assertThat(v.verify(v3, hmac.sign(v3), null)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_CUTOVER)
        // An EARLIER revision signed before the cutover stays valid.
        assertThat(v.verify(ID, hmac.sign(ID), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
        // Another product is unaffected.
        val otherProduct = ID.copy(productCode = "SAV-OTHER", revisionNumber = 9)
        assertThat(v.verify(otherProduct, hmac.sign(otherProduct), null)).isEqualTo(DualIrVerdict.VALID_CLASSICAL)
        // The ratchet only moves down.
        cutover.observeDual(v3)
        assertThat(cutover.firstDualRevisionNumber("SAV-FIXED")).isEqualTo(2)
    }

    @Test
    fun `unsigned - a revision with no signature is BROKEN before and after the cutover`() {
        val cutover = ObservedIrMlDsaCutover()
        val v = verifier(cutover = cutover)
        assertThat(v.verify(ID, null, null)).isEqualTo(DualIrVerdict.BROKEN_UNSIGNED)
        cutover.observeDual(ID)
        val later = ID.copy(revisionNumber = 2, revisionId = UUID.randomUUID())
        assertThat(v.verify(later, null, null)).isEqualTo(DualIrVerdict.BROKEN_UNSIGNED)
        // A lone ML-DSA half does not stand in for the missing classical signature.
        assertThat(v.verify(later, null, local.signMlDsa(later))).isEqualTo(DualIrVerdict.BROKEN_UNSIGNED)
    }

    @Test
    fun `key marker - a classical-only revision below the cutover under a dual-required key is BROKEN`() {
        val cutover = IrMlDsaCutover { 5L }
        val early = ID.copy(revisionNumber = 1)
        assertThat(verifier(cutover = cutover).verify(early, freshHmac.sign(early), null))
            .isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_KEY_MARKER)
        // The same revision under the legacy key is below the cutover and stays valid.
        assertThat(verifier(cutover = cutover).verify(early, hmac.sign(early), null))
            .isEqualTo(DualIrVerdict.VALID_CLASSICAL)
    }

    @Test
    fun `a wrong classical half is BROKEN whatever the ML-DSA half says`() {
        val bad = hmac.sign(ID).copy(signature = Base64.getEncoder().encodeToString(ByteArray(32)))
        assertThat(verifier().verify(ID, bad, local.signMlDsa(ID))).isEqualTo(DualIrVerdict.BROKEN_CLASSICAL)
    }

    @Test
    fun `the trusted set refuses a non ML-DSA-87 key`() {
        val mlDsa44 = KeyPairGenerator.getInstance("ML-DSA-44").generateKeyPair().public
        assertThatThrownBy { verifier(trusted = mapOf("k" to mlDsa44)) }.hasMessageContaining("ML-DSA-87")
    }

    companion object {
        private val CUSTODY: KeyPair = IrMlDsa87.generateKeyPair()
        private const val HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        private val ID =
            RevisionIdentity("SAV-FIXED", UUID.fromString("00000000-0000-0000-0000-0000000000a1"), 1, 1, HASH)
    }
}
