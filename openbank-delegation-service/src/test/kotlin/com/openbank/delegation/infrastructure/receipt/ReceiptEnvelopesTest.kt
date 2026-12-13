// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.delegation.application.port.out.MlDsaReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import com.openbank.delegation.domain.model.ApprovalReceiptStatement
import com.openbank.delegation.domain.model.ApprovalReceipts
import com.openbank.delegation.domain.model.ApprovalReceiptsV2
import com.openbank.delegation.domain.model.Jcs
import com.openbank.delegation.domain.model.ReceiptKey
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * ADR-0403 D3 step 2: the signer emits receipt v2 (ES256 + ML-DSA-87) only when format=v2, in the
 * exact wire format [ApprovalReceiptsV2] and `.github/scripts/verify-approval-receipt.py` verify.
 * Each emitted receipt and its key set are also written under build/receipt-v2-emitted, so the
 * offline Python verifier can be run against the signer's real output.
 */
class ReceiptEnvelopesTest {
    private val mapper = ObjectMapper().findAndRegisterModules()
    private val b64 = Base64.getUrlEncoder().withoutPadding()
    private val es = LocalReceiptSigner()
    private val ml = LocalMlDsaReceiptSigner()
    private val window = Instant.parse("2026-01-01T00:00:00Z") to Instant.parse("2027-01-01T00:00:00Z")

    private fun statement() = ApprovalReceiptStatement(
        receiptId = UUID.fromString("01938a3e-0000-7000-8000-000000000003"),
        proposalId = UUID.fromString("01938a3e-0000-7000-8000-0000000000aa"),
        payloadSha256 = "a".repeat(64),
        mcpClientId = "test-client",
        grantId = UUID.fromString("01938a3e-0000-7000-8000-0000000000bb"),
        approvedAt = Instant.parse("2026-12-02T10:15:30Z"),
        auditProducer = "delegation-service",
        auditSeq = 7,
        auditHash = "b".repeat(64),
    )

    private fun ecKey(): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(es.publicKeyDer()))
    private fun mlKey(): PublicKey =
        KeyFactory.getInstance("ML-DSA").generatePublic(X509EncodedKeySpec(ml.publicKeyDer()))
    private fun parse(json: String): Map<String, Any> = mapper.readValue(json)

    private fun v2Keys() = listOf(
        ReceiptKey(es.kid, "ES256", ecKey(), receiptVersion = 2, notBefore = window.first, notAfter = window.second),
        ReceiptKey(ml.kid, "ML-DSA-87", mlKey(), notBefore = window.first, notAfter = window.second, use = "sig"),
    )

    /** The published key-set shape the offline verifier reads (JWK for ES256, raw key for ML-DSA). */
    private fun keySetJson(): String {
        val point = (ecKey() as ECPublicKey).w
        fun coord(v: java.math.BigInteger) = b64.encodeToString(
            v.toByteArray().takeLast(32).toByteArray().let {
                ByteArray(32 - it.size) + it
            },
        )
        val rawMl = ml.publicKeyDer().takeLast(ApprovalReceiptsV2.ML_DSA_87_PUBLIC_KEY_BYTES).toByteArray()
        return mapper.writeValueAsString(
            mapOf(
                "v2CutoverAt" to "2026-12-01T00:00:00Z",
                "keys" to listOf(
                    mapOf(
                        "kty" to "EC", "crv" to "P-256", "kid" to es.kid, "alg" to "ES256", "use" to "sig",
                        "receiptVersion" to 2, "x" to coord(point.affineX), "y" to coord(point.affineY),
                        "notBefore" to "2026-01-01T00:00:00Z", "notAfter" to "2027-01-01T00:00:00Z",
                    ),
                    mapOf(
                        "kid" to ml.kid,
                        "alg" to "ML-DSA-87",
                        "use" to "sig",
                        "publicKey" to b64.encodeToString(rawMl),
                        "notBefore" to "2026-01-01T00:00:00Z",
                        "notAfter" to "2027-01-01T00:00:00Z",
                    ),
                ),
            ),
        )
    }

    private fun emit(name: String, text: String) {
        File("build/receipt-v2-emitted").apply { mkdirs() }.resolve(name).writeText(text)
    }

    @Test
    fun `format v2 emits a dual-signed receipt that the in-house v2 verifier accepts`() {
        val signed = ReceiptEnvelopes.sign(statement(), es, ml)
        val receipt = parse(signed.published)

        assertThat(receipt["v"]).isEqualTo(2)
        assertThat(receipt["alg"]).isEqualTo("ES256")
        assertThat(receipt["mlDsaAlg"]).isEqualTo("ML-DSA-87")
        assertThat(receipt["kid"]).isEqualTo(es.kid)
        assertThat(receipt["mlDsaKid"]).isEqualTo(ml.kid).isNotEqualTo(es.kid)
        assertThat(Base64.getUrlDecoder().decode(signed.mlDsaSignature)).hasSize(4627)
        // The stored body is exactly the signed JCS: both signatures excluded.
        assertThat(signed.body).isEqualTo(Jcs.canonicalize(receipt - "signature" - "mlDsaSignature"))
        assertThat(ApprovalReceiptsV2.verify(receipt, ecKey(), mlKey())).isTrue()
        assertThat(ApprovalReceiptsV2.verify(receipt, v2Keys(), Instant.parse("2026-12-01T00:00:00Z"))).isTrue()

        emit("receipt.json", signed.published)
        emit("receipt-keys.json", keySetJson())
        val tampered = receipt + ("mlDsaSignature" to b64.encodeToString(ByteArray(4627) { 1 }))
        emit("receipt.ml-dsa-tampered.json", Jcs.canonicalize(tampered))
    }

    @Test
    fun `format v1 (the default) is byte-for-byte the v1 receipt, with no ML-DSA field`() {
        val signed = ReceiptEnvelopes.sign(statement(), es, null)
        val receipt = parse(signed.published)

        assertThat(receipt["v"]).isEqualTo(1)
        assertThat(receipt.keys.filter { it.startsWith("mlDsa") }).isEmpty()
        assertThat(signed.mlDsaSignature).isNull()
        val body = statement().body(es.kid)
        assertThat(signed.body).isEqualTo(Jcs.canonicalize(body))
        assertThat(signed.published).isEqualTo(ApprovalReceipts.published(body, signed.signature))
        val v1Key = ReceiptKey(es.kid, "ES256", ecKey(), notBefore = window.first, notAfter = window.second)
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(v1Key))).isTrue()
        assertThat(ReceiptSignerProducer().selectFormat("v1", "local", none(), none(), TEST) { error("no kms") })
            .isEqualTo(ReceiptFormat.V1)
    }

    @Test
    fun `sabotage - an ML-DSA half that does not verify is never emitted, and a broken one is rejected`() {
        val otherKey = LocalMlDsaReceiptSigner()
        val wrongKey = object : MlDsaReceiptSigner {
            override val kid: String = ml.kid
            override fun sign(input: ByteArray): ByteArray = otherKey.sign(input) // not the published key
            override fun publicKeyDer(): ByteArray = ml.publicKeyDer()
        }
        assertThatThrownBy { ReceiptEnvelopes.sign(statement(), es, wrongKey) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java)
            .hasMessageStartingWith("signature_mismatch")

        val receipt = parse(ReceiptEnvelopes.sign(statement(), es, ml).published)
        val sig = Base64.getUrlDecoder().decode(receipt["mlDsaSignature"] as String)
        sig[100] = (sig[100].toInt() xor 1).toByte()
        val flipped = receipt + ("mlDsaSignature" to b64.encodeToString(sig))
        assertThat(ApprovalReceiptsV2.verify(flipped, ecKey(), mlKey())).isFalse()
        assertThat(ApprovalReceiptsV2.verify(receipt - "mlDsaSignature", ecKey(), mlKey())).isFalse()
        // Stripped to v1 and relabelled: refused under a receiptVersion-2 key.
        val downgraded = receipt - "mlDsaSignature" - "mlDsaAlg" - "mlDsaKid" + ("v" to 1)
        assertThat(ApprovalReceiptsV2.verify(downgraded, v2Keys(), Instant.parse("2026-12-01T00:00:00Z"))).isFalse()
    }

    @Test
    fun `an ML-DSA answer of the wrong length is refused as signature_malformed before verification`() {
        listOf(0, 4626, 4628).forEach { size ->
            val malformed = object : MlDsaReceiptSigner {
                override val kid: String = ml.kid
                override fun sign(input: ByteArray): ByteArray = ml.sign(input).copyOf(size)
                override fun publicKeyDer(): ByteArray = ml.publicKeyDer()
            }
            assertThatThrownBy { ReceiptEnvelopes.sign(statement(), es, malformed) }
                .isInstanceOf(ReceiptSignerUnavailableException::class.java)
                .hasMessageStartingWith("signature_malformed")
        }
        assertThat(ReceiptSigningJob.STUCK_REASONS).contains("signature_malformed")
        assertThat(ReceiptLagGauges.REASONS).contains("signature_malformed")
    }

    private fun none() = java.util.Optional.empty<String>()

    private companion object {
        val TEST = io.quarkus.runtime.LaunchMode.TEST
    }
}
