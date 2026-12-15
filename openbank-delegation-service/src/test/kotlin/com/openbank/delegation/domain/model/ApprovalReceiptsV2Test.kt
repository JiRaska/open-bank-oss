// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.domain.model

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.NamedParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

/** ADR-0403 D2/D3 step 1: the in-house verify path for receipt v2 (ES256 + ML-DSA-87). */
class ApprovalReceiptsV2Test {
    private val dir = File("../openbank-contracts/openbank-delegation-service/receipt-test-vector-v2")
    private val mapper = ObjectMapper().findAndRegisterModules()
    private val b64 = Base64.getUrlDecoder()

    private fun json(name: String): Map<String, Any> = mapper.readValue(File(dir, name))

    private val entries: List<Map<String, Any>> by lazy {
        @Suppress("UNCHECKED_CAST")
        (json("receipt-keys.json")["keys"] as List<Map<String, Any>>)
    }
    private val esEntry by lazy { entries.single { it["alg"] == "ES256" } }
    private val mlEntry by lazy { entries.single { it["alg"] == "ML-DSA-87" } }

    private fun esKey(): PublicKey {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val point = ECPoint(
            BigInteger(1, b64.decode(esEntry["x"] as String)),
            BigInteger(1, b64.decode(esEntry["y"] as String)),
        )
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
    }

    private fun mlKey(): PublicKey = ApprovalReceiptsV2.mlDsa87PublicKey(b64.decode(mlEntry["publicKey"] as String))

    private fun keySet(
        esKey: PublicKey = esKey(),
        receiptVersion: Int? = 2,
        notBefore: Instant? = Instant.parse("2026-01-01T00:00:00Z"),
        notAfter: Instant? = Instant.parse("2027-01-01T00:00:00Z"),
        use: String? = "sig",
    ) = listOf(
        ReceiptKey(
            esEntry["kid"] as String,
            "ES256",
            esKey,
            receiptVersion = receiptVersion,
            notBefore = notBefore,
            notAfter = notAfter,
        ),
        ReceiptKey(
            mlEntry["kid"] as String,
            "ML-DSA-87",
            mlKey(),
            notBefore = notBefore,
            notAfter = notAfter,
            use = use,
        ),
    )

    private fun ec(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun sign(alg: String, key: PrivateKey, input: ByteArray): ByteArray = Signature.getInstance(alg).run {
        initSign(key)
        update(input)
        sign()
    }

    private fun freshStatement() = ApprovalReceiptStatement(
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

    private fun freshKeys(es: KeyPair, ml: KeyPair) = listOf(
        ReceiptKey(
            "es-kid",
            "ES256",
            es.public,
            receiptVersion = 2,
            notBefore = Instant.parse("2026-01-01T00:00:00Z"),
            notAfter = Instant.parse("2027-01-01T00:00:00Z"),
        ),
        ReceiptKey(
            "ml-kid",
            "ML-DSA-87",
            ml.public,
            notBefore = Instant.parse("2026-01-01T00:00:00Z"),
            notAfter = Instant.parse("2027-01-01T00:00:00Z"),
            use = "sig",
        ),
    )

    private fun dualSigned(body: Map<String, Any>, es: KeyPair, ml: KeyPair): Map<String, Any> {
        val input = "openbank.mcp.proposal.receipt.v2".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) +
            Jcs.canonicalize(body).toByteArray(Charsets.UTF_8)
        return body + mapOf(
            "signature" to ApprovalReceipts.derToJose(sign("SHA256withECDSA", es.private, input)),
            "mlDsaSignature" to
                Base64.getUrlEncoder().withoutPadding().encodeToString(sign("ML-DSA", ml.private, input)),
        )
    }

    @Test
    fun `the committed dual-signed vector verifies and its signing input matches byte for byte`() {
        val receipt = json("receipt.json")
        assertThat(ApprovalReceiptsV2.verify(receipt, esKey(), mlKey())).isTrue()
        assertThat(ApprovalReceiptsV2.verify(receipt, keySet())).isTrue()
        assertThat(HexFormat.of().formatHex(ApprovalReceiptsV2.signingInput(receipt - "signature" - "mlDsaSignature")))
            .isEqualTo(File(dir, "signing-input.txt").readText().trim())
    }

    @Test
    fun `a valid ES256 half with a tampered ML-DSA half is REJECTED`() {
        val tampered = json("receipt.ml-dsa-tampered.json")
        assertThat(tampered["signature"]).isEqualTo(json("receipt.json")["signature"])
        assertThat(ApprovalReceiptsV2.verify(tampered, esKey(), mlKey())).isFalse()
        assertThat(ApprovalReceiptsV2.verify(tampered, keySet())).isFalse()
    }

    @Test
    fun `malformed, mislabelled and mis-sized v2 receipts are rejected`() {
        val r = json("receipt.json")
        val bad = listOf(
            r + ("mcpClientId" to "other"),
            r - "mlDsaSignature",
            r - "signature",
            r - "mlDsaAlg",
            r - "mlDsaKid",
            r + ("alg" to "ES384"),
            r + ("mlDsaAlg" to "ML-DSA-65"),
            r + ("mlDsaKid" to r["kid"]!!),
            r + ("mlDsaSignature" to (r["mlDsaSignature"] as String).dropLast(4)),
            r + ("v" to 1),
        )
        bad.forEach { assertThat(ApprovalReceiptsV2.verify(it, keySet())).describedAs(it.keys.toString()).isFalse() }
        val v1 = mapper.readValue<Map<String, Any>>(
            File("../openbank-contracts/openbank-delegation-service/receipt-test-vector/receipt.json"),
        )
        assertThat(ApprovalReceiptsV2.verify(v1, esKey(), mlKey())).isFalse()
    }

    @Test
    fun `both key windows and ML-DSA signing use are mandatory at the key-set boundary`() {
        val receipt = json("receipt.json")
        val approvedAt = Instant.parse(receipt["approvedAt"] as String)
        assertThat(ApprovalReceiptsV2.verify(receipt, keySet(notBefore = approvedAt))).isTrue()
        listOf(
            keySet(notBefore = approvedAt.plusSeconds(1)),
            keySet(notAfter = approvedAt),
            keySet(notAfter = approvedAt.minusSeconds(1)),
            keySet(notBefore = null),
            keySet(notAfter = null),
            keySet(use = null),
            keySet(use = "enc"),
        ).forEach { keys -> assertThat(ApprovalReceiptsV2.verify(receipt, keys)).isFalse() }
        val (es, ml) = keySet()
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(es.copy(notBefore = approvedAt.plusSeconds(1)), ml)))
            .isFalse()
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(es, ml.copy(notAfter = approvedAt)))).isFalse()
    }

    @Test
    fun `each key must serve only its own role and algorithm`() {
        val receipt = json("receipt.json")
        assertThat(ApprovalReceiptsV2.verify(receipt, keySet(receiptVersion = null))).isFalse()
        val (es, ml) = keySet()
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(es, ml.copy(alg = "ML-DSA-65")))).isFalse()
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(es.copy(alg = "ML-DSA-87"), ml))).isFalse()
        // The EC key published under the ML-DSA kid: the ES256 entry never serves the ML-DSA check.
        assertThat(ApprovalReceiptsV2.verify(receipt, listOf(es, ml.copy(alg = "ML-DSA-87", publicKey = es.publicKey))))
            .isFalse()
        val mlDsa65 = KeyPairGenerator.getInstance("ML-DSA").apply { initialize(NamedParameterSpec.ML_DSA_65) }
        assertThat(
            ApprovalReceiptsV2.verify(receipt, listOf(es, ml.copy(publicKey = mlDsa65.generateKeyPair().public))),
        )
            .isFalse()
    }

    @Test
    fun `DOWNGRADE - v1 re-signing is REJECTED unless an unmarked key ends by the published cutover`() {
        // The attacker who can forge ES256 is simulated by owning the ES256 key the kid names.
        val attacker = ec()
        val body = json("receipt.json") - "signature" - "mlDsaSignature" - "mlDsaAlg" - "mlDsaKid" + ("v" to 1)
        val input = ApprovalReceipts.signingInput(body)
        val downgraded =
            body + ("signature" to ApprovalReceipts.derToJose(sign("SHA256withECDSA", attacker.private, input)))
        val cutover = Instant.parse("2027-01-01T00:00:00Z")
        val marked = keySet(esKey = attacker.public)
        val legacy = marked.first().copy(receiptVersion = null, notAfter = Instant.parse("2027-12-01T00:00:00Z"))
        val v2Es = marked.first().copy(kid = "v2-es", publicKey = ec().public)
        // Under the receiptVersion-2 kid itself.
        assertThat(ApprovalReceiptsV2.verify(downgraded, marked, cutover)).isFalse()
        // A marked key is present and the set publishes no cutover: fail closed.
        assertThat(ApprovalReceiptsV2.verify(downgraded, listOf(legacy, v2Es, marked.last()))).isFalse()
        // An unmarked key whose window reaches past the cutover.
        assertThat(ApprovalReceiptsV2.verify(downgraded, listOf(legacy, v2Es, marked.last()), cutover)).isFalse()
        // approvedAt at or after the cutover, even under a key that ends by it.
        val ended = legacy.copy(notAfter = cutover)
        // (Kotlin leaves windows to the loader, so this isolates the approvedAt rule: notAfter <= cutover.)
        val early = legacy.copy(notAfter = Instant.parse("2026-12-01T00:00:00Z"))
        assertThat(
            ApprovalReceiptsV2.verify(downgraded, listOf(early), Instant.parse("2026-12-02T10:15:30Z")),
        ).isFalse()
        // Control: an unmarked key ending at the cutover, approvedAt before it, next to v2 keys, verifies.
        assertThat(ApprovalReceiptsV2.verify(downgraded, listOf(ended, v2Es, marked.last()), cutover)).isTrue()
    }

    @Test
    fun `the 4096 cap counts UTF-8 bytes, not chars`() {
        // 41 + 2100 chars = 2141 chars, but each é is 2 bytes: 33 + 6 + 4200 + 2 = 4241 bytes.
        val body = mapOf("x" to "é".repeat(2100))
        assertThatThrownBy { ApprovalReceiptsV2.signingInput(body) }.isInstanceOf(IllegalArgumentException::class.java)
        val receipt = json("receipt.json") + ("mcpClientId" to "é".repeat(2000))
        assertThat(ApprovalReceiptsV2.verify(receipt, esKey(), mlKey())).isFalse()
    }

    @Test
    fun `the signing input cap is 4096 bytes inclusive`() {
        // prefix (33) + {"x":" (6) + n + "} (2) = 41 + n
        assertThat(ApprovalReceiptsV2.signingInput(mapOf("x" to "y".repeat(4055)))).hasSize(4096)
        assertThatThrownBy { ApprovalReceiptsV2.signingInput(mapOf("x" to "y".repeat(4056))) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an EC key on another curve never serves the ES256 check`() {
        val p384 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        assertThat(ReceiptKey("k", "ES256", p384.public).servesEs256()).isFalse()
        assertThat(ReceiptKey("k", "ES256", ec().public).servesEs256()).isTrue()
    }

    @Test
    fun `DOWNGRADE - a v2 body re-signed as v1 under the v2 kid is REJECTED, cutover by key`() {
        // The attacker who can forge ES256 is simulated by owning the ES256 key the kid names.
        val attacker = ec()
        val body = json("receipt.json") - "signature" - "mlDsaSignature" - "mlDsaAlg" - "mlDsaKid" + ("v" to 1)
        val downgraded = body +
            (
                "signature" to
                    ApprovalReceipts.derToJose(
                        sign("SHA256withECDSA", attacker.private, ApprovalReceipts.signingInput(body)),
                    )
                )
        val keys = keySet(esKey = attacker.public)
        assertThat(ApprovalReceiptsV2.verify(downgraded, keys)).isFalse()
        val legacy = keys.first().copy(receiptVersion = null, notAfter = Instant.parse("2027-12-01T00:00:00Z"))
        assertThat(
            ApprovalReceiptsV2.verify(downgraded, listOf(legacy), v2CutoverAt = Instant.parse("2027-01-01T00:00:00Z")),
        )
            .isFalse()
        // Control: the same bytes under an unmarked legacy key ending before the cutover verify,
        // so the guards above are what rejects.
        val ended = legacy.copy(notAfter = Instant.parse("2026-12-31T00:00:00Z"))
        assertThat(
            ApprovalReceiptsV2.verify(downgraded, listOf(ended), v2CutoverAt = Instant.parse("2027-01-01T00:00:00Z")),
        )
            .isTrue()
        assertThat(ApprovalReceiptsV2.verify(downgraded, listOf(legacy))).isTrue()
        val reusedAttackerKey = keys.first().copy(kid = "legacy-reused", receiptVersion = null)
        val downgradedUnderLegacyKid = downgraded - "kid" + ("kid" to "legacy-reused")
        assertThat(
            ApprovalReceiptsV2.verify(downgradedUnderLegacyKid, listOf(reusedAttackerKey, keys.first())),
        ).isFalse()
        val reusedVectorKey = keySet().first().copy(kid = "legacy-reused", receiptVersion = null)
        assertThat(ApprovalReceiptsV2.verify(json("receipt.json"), listOf(reusedVectorKey) + keySet())).isFalse()
    }

    @Test
    fun `malformed JCS values return false instead of escaping the Boolean verifier`() {
        val v2 = json("receipt.json") + ("mcpClientId" to listOf("not-a-jcs-receipt-value"))
        assertThat(ApprovalReceiptsV2.verify(v2, keySet())).isFalse()
        assertThat(ApprovalReceiptsV2.verify(v2, esKey(), mlKey())).isFalse()
        val v1 = mapper.readValue<Map<String, Any>>(
            File("../openbank-contracts/openbank-delegation-service/receipt-test-vector/receipt.json"),
        ) + ("mcpClientId" to listOf("not-a-jcs-receipt-value"))
        assertThat(ApprovalReceiptsV2.verify(v1, keySet(receiptVersion = null))).isFalse()
        listOf("\uD800", "\uDC00").forEach { surrogate ->
            val invalid = json("receipt.json") + ("mcpClientId" to surrogate)
            assertThat(ApprovalReceiptsV2.verify(invalid, keySet())).isFalse()
            assertThat(ApprovalReceiptsV2.verify(invalid, esKey(), mlKey())).isFalse()
        }
    }

    @Test
    fun `the signing input cap is exactly 4096 UTF-8 bytes in every verify path`() {
        val receipt = json("receipt.json")
        val body = receipt - "signature" - "mlDsaSignature"
        fun bodyWithClient(clientId: String) = body + ("mcpClientId" to clientId)

        val emptySize = ApprovalReceiptsV2.signingInput(bodyWithClient("")).size
        val ascii = "a".repeat(ApprovalReceiptsV2.MAX_SIGNING_INPUT_BYTES - emptySize)
        assertThat(ApprovalReceiptsV2.signingInput(bodyWithClient(ascii))).hasSize(4096)
        val oversized = listOf(ascii + "a", "é".repeat(ascii.length), "😀".repeat(ascii.length))
        oversized.forEach { clientId ->
            assertThatThrownBy { ApprovalReceiptsV2.signingInput(bodyWithClient(clientId)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            val invalid = bodyWithClient(clientId) +
                mapOf("signature" to receipt["signature"]!!, "mlDsaSignature" to receipt["mlDsaSignature"]!!)
            assertThat(ApprovalReceiptsV2.verify(invalid, keySet())).isFalse()
            assertThat(ApprovalReceiptsV2.verify(invalid, esKey(), mlKey())).isFalse()
        }
    }

    @Test
    fun `key-set verification accepts only the canonical UTC approvedAt grammar`() {
        val receipt = json("receipt.json")
        listOf(
            "2026-12-02T11:15:30+01:00",
            "2026-12-02T10:15Z",
            "2026-12-02T10:15:30.1234567890Z",
        ).forEach { approvedAt ->
            assertThat(ApprovalReceiptsV2.verify(receipt + ("approvedAt" to approvedAt), keySet())).isFalse()
        }
    }

    @Test
    fun `every required v1 statement field is mandatory in a dual-signed v2 body`() {
        val es = ec()
        val ml = KeyPairGenerator.getInstance("ML-DSA").apply { initialize(NamedParameterSpec.ML_DSA_87) }
            .generateKeyPair()
        val body = ApprovalReceiptsV2.body(freshStatement(), "es-kid", "ml-kid")
        assertThat(ApprovalReceiptsV2.verify(dualSigned(body, es, ml), freshKeys(es, ml))).isTrue()
        listOf("receiptId", "proposalId", "payloadSha256", "mcpClientId", "grantId", "approvedAt", "auditRef")
            .forEach { field ->
                val malformed = dualSigned(body - field, es, ml)
                assertThat(ApprovalReceiptsV2.verify(malformed, es.public, ml.public)).describedAs(field).isFalse()
                assertThat(ApprovalReceiptsV2.verify(malformed, freshKeys(es, ml))).describedAs(field).isFalse()
            }
    }

    @Test
    fun `dual-signed exact UTF-8 cap pairs decide both verify overloads`() {
        val es = ec()
        val ml = KeyPairGenerator.getInstance("ML-DSA").apply { initialize(NamedParameterSpec.ML_DSA_87) }
            .generateKeyPair()
        val body = ApprovalReceiptsV2.body(freshStatement(), "es-kid", "ml-kid")
        fun withClient(clientId: String) = body + ("mcpClientId" to clientId)
        val emptySize = ApprovalReceiptsV2.signingInput(withClient("")).size
        val remaining = ApprovalReceiptsV2.MAX_SIGNING_INPUT_BYTES - emptySize
        val exactValues = listOf(
            "a".repeat(remaining),
            "é".repeat(remaining / 2) + "x".repeat(remaining % 2),
            "😀".repeat(remaining / 4) + "x".repeat(remaining % 4),
        )
        exactValues.forEach { exact ->
            val accepted = dualSigned(withClient(exact), es, ml)
            assertThat(ApprovalReceiptsV2.signingInput(withClient(exact))).hasSize(4096)
            assertThat(ApprovalReceiptsV2.verify(accepted, es.public, ml.public)).isTrue()
            assertThat(ApprovalReceiptsV2.verify(accepted, freshKeys(es, ml))).isTrue()
            val overBody = withClient(exact + "x")
            val overInput = "openbank.mcp.proposal.receipt.v2".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) +
                Jcs.canonicalize(overBody).toByteArray(Charsets.UTF_8)
            assertThat(overInput).hasSize(4097)
            val rejected = dualSigned(overBody, es, ml)
            assertThat(ApprovalReceiptsV2.verify(rejected, es.public, ml.public)).isFalse()
            assertThat(ApprovalReceiptsV2.verify(rejected, freshKeys(es, ml))).isFalse()
        }
    }

    @Test
    fun `dual-signed approvedAt mutations prove canonical UTC grammar`() {
        val es = ec()
        val ml = KeyPairGenerator.getInstance("ML-DSA").apply { initialize(NamedParameterSpec.ML_DSA_87) }
            .generateKeyPair()
        val body = ApprovalReceiptsV2.body(freshStatement(), "es-kid", "ml-kid")
        listOf("2026-12-02T10:15:30.1Z", "2026-12-02T10:15:30.123456789Z").forEach { approvedAt ->
            val accepted = dualSigned(body + ("approvedAt" to approvedAt), es, ml)
            assertThat(ApprovalReceiptsV2.verify(accepted, freshKeys(es, ml))).isTrue()
        }
        listOf(
            "2026-12-02T11:15:30+01:00",
            "2026-12-02T10:15Z",
            "2026-12-02T10:15:30.1234567890Z",
        ).forEach { approvedAt ->
            val rejected = dualSigned(body + ("approvedAt" to approvedAt), es, ml)
            assertThat(ApprovalReceiptsV2.verify(rejected, freshKeys(es, ml))).isFalse()
        }
    }

    @Test
    fun `a receipt dual-signed with fresh JDK keys verifies, and either key swapped for a stranger's fails`() {
        val statement = ApprovalReceiptStatement(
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
        val ml = KeyPairGenerator.getInstance("ML-DSA").apply { initialize(NamedParameterSpec.ML_DSA_87) }
        val (es, pq) = ec() to ml.generateKeyPair()
        val body = ApprovalReceiptsV2.body(statement, "es-kid", "ml-kid")
        assertThat(body).containsEntry("v", 2).containsEntry("alg", "ES256")
            .containsEntry("mlDsaAlg", "ML-DSA-87").containsEntry("mlDsaKid", "ml-kid")
        val input = ApprovalReceiptsV2.signingInput(body)
        val receipt = body + mapOf(
            "signature" to ApprovalReceipts.derToJose(sign("SHA256withECDSA", es.private, input)),
            "mlDsaSignature" to
                Base64.getUrlEncoder().withoutPadding().encodeToString(sign("ML-DSA", pq.private, input)),
        )
        val raw = pq.public.encoded.copyOfRange(
            pq.public.encoded.size - ApprovalReceiptsV2.ML_DSA_87_PUBLIC_KEY_BYTES,
            pq.public.encoded.size,
        )
        assertThat(ApprovalReceiptsV2.mlDsa87PublicKey(raw)).isEqualTo(pq.public)
        assertThat(ApprovalReceiptsV2.verify(receipt, es.public, pq.public)).isTrue()
        assertThat(ApprovalReceiptsV2.verify(receipt, ec().public, pq.public)).isFalse()
        assertThat(ApprovalReceiptsV2.verify(receipt, es.public, ml.generateKeyPair().public)).isFalse()
        listOf("secp384r1", "secp521r1").forEach { curve ->
            val wrongCurve = ec(curve).public
            assertThat(ReceiptKey("es-kid", "ES256", wrongCurve, receiptVersion = 2).servesEs256()).isFalse()
            assertThat(ApprovalReceiptsV2.verify(receipt, wrongCurve, pq.public)).isFalse()
            val wrongCurveKeys = listOf(
                ReceiptKey(
                    "es-kid",
                    "ES256",
                    wrongCurve,
                    receiptVersion = 2,
                    notBefore = Instant.parse("2026-01-01T00:00:00Z"),
                    notAfter = Instant.parse("2027-01-01T00:00:00Z"),
                ),
                ReceiptKey(
                    "ml-kid",
                    "ML-DSA-87",
                    pq.public,
                    notBefore = Instant.parse("2026-01-01T00:00:00Z"),
                    notAfter = Instant.parse("2027-01-01T00:00:00Z"),
                    use = "sig",
                ),
            )
            assertThat(ApprovalReceiptsV2.verify(receipt, wrongCurveKeys)).isFalse()
        }
    }
}
