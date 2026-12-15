// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.domain.model

import com.openbank.delegation.infrastructure.receipt.LocalReceiptSigner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.UUID

/** ADR-0401 D1: canonical form, domain separation and signature encoding of a receipt. */
class ApprovalReceiptsTest {
    private val statement = ApprovalReceiptStatement(
        receiptId = UUID.fromString("01938a3e-0000-7000-8000-000000000001"),
        proposalId = UUID.fromString("01938a3e-0000-7000-8000-0000000000aa"),
        payloadSha256 = "a".repeat(64),
        mcpClientId = "test-client",
        grantId = UUID.fromString("01938a3e-0000-7000-8000-0000000000bb"),
        approvedAt = Instant.parse("2026-12-02T10:15:30Z"),
        auditProducer = "delegation-service",
        auditSeq = 42,
        auditHash = "b".repeat(64),
    )

    @Test
    fun `JCS sorts members by name, emits integers bare and escapes like JSON stringify`() {
        assertThat(Jcs.canonicalize(mapOf("b" to 1, "a" to mapOf("z" to "\u0001\"\\é", "y" to 7L))))
            .isEqualTo("""{"a":{"y":7,"z":"\u0001\"\\é"},"b":1}""")
        assertThatThrownBy { Jcs.canonicalize(mapOf("x" to 1.5)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `JCS rejects lone surrogates excessive nesting and output beyond its caller bound`() {
        listOf("\uD800", "\uDC00").forEach { surrogate ->
            assertThatThrownBy { Jcs.canonicalize(mapOf("mcpClientId" to surrogate)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { Jcs.canonicalize(mapOf("auditRef" to mapOf("hash" to surrogate))) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { Jcs.canonicalize(mapOf(surrogate to "value")) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        var nested: Any = "value"
        repeat(65) { nested = mapOf("nested" to nested) }
        assertThatThrownBy { Jcs.canonicalize(nested) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { Jcs.canonicalize(mapOf("x" to "y".repeat(20)), maxChars = 10) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the signed body names its type, version, key and algorithm and never the payee`() {
        val body = statement.body("kid-1")
        assertThat(body).containsEntry("type", "openbank.mcp.proposal.receipt").containsEntry("v", 1)
            .containsEntry("kid", "kid-1").containsEntry("alg", "ES256").doesNotContainKey("signature")
        assertThat(body["auditRef"])
            .isEqualTo(mapOf("producer" to "delegation-service", "seq" to 42L, "hash" to "b".repeat(64)))
        assertThat(body["approvedAt"]).isEqualTo("2026-12-02T10:15:30Z")
    }

    @Test
    fun `a receipt verifies over prefix plus JCS, and fails without the prefix or with one changed field`() {
        val signer = LocalReceiptSigner()
        val body = statement.body(signer.kid)
        val jose = ApprovalReceipts.derToJose(signer.signDer(ApprovalReceipts.signingInput(body)))
        assertThat(java.util.Base64.getUrlDecoder().decode(jose)).hasSize(64)

        fun verifies(input: ByteArray): Boolean = Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(signer.publicKeyDer())))
            update(input)
            verify(ApprovalReceipts.joseToDer(jose))
        }
        assertThat(verifies(ApprovalReceipts.signingInput(body))).isTrue()
        // Domain separation: the same JCS bytes without the prefix are NOT what was signed.
        assertThat(verifies(Jcs.canonicalize(body).toByteArray())).isFalse()
        assertThat(verifies(ApprovalReceipts.signingInput(body + ("payloadSha256" to "c".repeat(64))))).isFalse()
    }

    /**
     * ADR-0401's committed test vector, the one the offline verifier (verify-approval-receipt.py) is
     * pinned to: this module must canonicalise it to the SAME signing input and accept its signature
     * through its own r||s -> DER conversion, so a receipt it signs is one that tool verifies.
     */
    @Test
    fun `the ADR-0401 test vector canonicalises to the committed signing input and verifies`() {
        val dir = java.io.File("../openbank-contracts/openbank-delegation-service/receipt-test-vector")
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()

        @Suppress("UNCHECKED_CAST")
        val receipt = mapper.readValue(java.io.File(dir, "receipt.json"), Map::class.java) as Map<String, Any>
        val body = receipt - "signature"
        val input = ApprovalReceipts.signingInput(body)
        assertThat(java.util.HexFormat.of().formatHex(input))
            .isEqualTo(java.io.File(dir, "signing-input.txt").readText().trim())

        val jwk = mapper.readTree(java.io.File(dir, "receipt-keys.json")).get("keys").single()
        val dec = java.util.Base64.getUrlDecoder()
        val point = java.security.spec.ECPoint(
            java.math.BigInteger(1, dec.decode(jwk.get("x").asText())),
            java.math.BigInteger(1, dec.decode(jwk.get("y").asText())),
        )
        val params = (LocalReceiptSigner.generate().public as java.security.interfaces.ECPublicKey).params
        val key = java.security.KeyFactory.getInstance("EC")
            .generatePublic(java.security.spec.ECPublicKeySpec(point, params))
        val verifies = Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(input)
            verify(ApprovalReceipts.joseToDer(receipt["signature"] as String))
        }
        assertThat(verifies).isTrue()
    }

    @Test
    fun `DER and JOSE round-trip for short and full-width coordinates`() {
        repeat(50) {
            val signer = LocalReceiptSigner()
            val der = signer.signDer(byteArrayOf(it.toByte()))
            val jose = ApprovalReceipts.derToJose(der)
            assertThat(ApprovalReceipts.derToJose(ApprovalReceipts.joseToDer(jose))).isEqualTo(jose)
        }
    }
}
