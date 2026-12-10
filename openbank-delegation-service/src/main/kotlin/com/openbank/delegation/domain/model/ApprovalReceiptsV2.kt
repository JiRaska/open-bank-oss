// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.domain.model

import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.HexFormat

/**
 * ADR-0403 D2/D3 step 1: receipt format v2 = v1 plus an ML-DSA-87 signature. Verify side only;
 * the signer still emits v1 until D3 step 2. Pure JDK (ML-DSA is built in from JDK 24, JEP 497).
 *
 * The specification below is the one in `.github/scripts/verify-approval-receipt.py`'s
 * docstring, byte for byte:
 *
 * Receipt format v2 (ADR-0403 D2/D3; the KDoc of ApprovalReceiptsV2 states the same, verbatim):
 *   * the signed body keeps every v1 field, with `v` = 2, `alg` = "ES256" and `kid` naming a FRESH
 *     ES256 key, and adds `mlDsaAlg` = "ML-DSA-87" and `mlDsaKid` (!= `kid`) naming the ML-DSA key;
 *     distinct kids MUST NOT carry the same EC public key, because that would bypass the downgrade guard;
 *   * the envelope keeps `signature` and adds `mlDsaSignature`;
 *   * signing input = b"openbank.mcp.proposal.receipt.v2" + b"\x00" + JCS(receipt without
 *     "signature" and without "mlDsaSignature"); BOTH signatures are over these same bytes, and the
 *     whole signing input is at most 4096 bytes (RAW ML-DSA only, never EXTERNAL_MU);
 *   * `signature` is ES256, JOSE r||s (64 bytes), base64url without padding;
 *   * `mlDsaSignature` is ML-DSA-87 (FIPS 204, pure, empty context), the raw 4627-byte signature,
 *     base64url without padding;
 *   * key set: the `kid` entry is {"kty":"EC","crv":"P-256","alg":"ES256","receiptVersion":2,x,y,...};
 *     the `mlDsaKid` entry is {"alg":"ML-DSA-87","use":"sig","publicKey":<raw 2592-byte public key,
 *     base64url>,...}; each carries its own notBefore/notAfter and `approvedAt` must lie in BOTH;
 *   * REJECTED, never anything milder: a missing `mlDsaAlg`, `mlDsaKid`, `signature` or
 *     `mlDsaSignature`; another alg or mlDsaAlg; `mlDsaKid` == `kid`; a key entry whose alg does
 *     not match the role it is resolved for; an ES256 entry without receiptVersion 2; a wrong
 *     signature or key length; a signing input over 4096 bytes.
 *   Cutover is by KEY: the key set publishes a top-level `v2CutoverAt`, REQUIRED as soon as any
 *   entry carries receiptVersion 2. A v1 receipt verifies only under an unmarked ES256 key whose
 *   notAfter <= v2CutoverAt, and only if its approvedAt < v2CutoverAt. A key set with a
 *   receiptVersion-2 key and no v2CutoverAt REJECTS every v1 receipt (fail closed). A v1 check
 *   never accepts a v2 body (`v` and the algorithms are signed), and a v2 body is never checked
 *   as v1 (the domain differs).
 */
object ApprovalReceiptsV2 {
    const val VERSION = 2
    const val ML_DSA_ALG = "ML-DSA-87"
    const val SIGNATURE_FIELD = "signature"
    const val ML_DSA_SIGNATURE_FIELD = "mlDsaSignature"
    const val ML_DSA_87_SIGNATURE_BYTES = 4627
    const val ML_DSA_87_PUBLIC_KEY_BYTES = 2592
    const val MAX_SIGNING_INPUT_BYTES = 4096
    private const val ES256_SIGNATURE_BYTES = 64

    private val PREFIX: ByteArray = "openbank.mcp.proposal.receipt.v2".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    /** DER SubjectPublicKeyInfo header for a raw ML-DSA-87 key (OID 2.16.840.1.101.3.4.3.19). */
    private val ML_DSA_87_SPKI_HEADER: ByteArray = HexFormat.of().parseHex(
        "30820a32300b060960864801650304031303820a2100",
    )

    /** The v2 body for ES256 key [kid] and ML-DSA-87 key [mlDsaKid]: every field, both signatures excluded. */
    fun body(statement: ApprovalReceiptStatement, kid: String, mlDsaKid: String): Map<String, Any> {
        require(kid.isNotEmpty() && mlDsaKid.isNotEmpty() && kid != mlDsaKid) { "kid and mlDsaKid must be distinct" }
        return statement.body(kid) + mapOf("v" to VERSION, "mlDsaAlg" to ML_DSA_ALG, "mlDsaKid" to mlDsaKid)
    }

    /** The one byte string both signatures cover; over [MAX_SIGNING_INPUT_BYTES] is refused (RAW only). */
    fun signingInput(body: Map<String, Any>): ByteArray {
        require(SIGNATURE_FIELD !in body && ML_DSA_SIGNATURE_FIELD !in body) {
            "signing input excludes both signatures"
        }
        // The char cap is only a cheap pre-filter: a non-ASCII char is 2-4 UTF-8 bytes, so the
        // encoded size is what KMS RAW and the offline verifier bound, and it is checked again here.
        val input = PREFIX + Jcs.canonicalize(body, maxChars = MAX_SIGNING_INPUT_BYTES - PREFIX.size)
            .toByteArray(Charsets.UTF_8)
        require(input.size <= MAX_SIGNING_INPUT_BYTES) { "v2 signing input over $MAX_SIGNING_INPUT_BYTES bytes" }
        return input
    }

    /** A raw 2592-byte ML-DSA-87 public key (the key set's `publicKey`) as a JCA key. */
    fun mlDsa87PublicKey(raw: ByteArray): PublicKey {
        require(raw.size == ML_DSA_87_PUBLIC_KEY_BYTES) {
            "ML-DSA-87 public key must be $ML_DSA_87_PUBLIC_KEY_BYTES bytes"
        }
        return KeyFactory.getInstance("ML-DSA").generatePublic(X509EncodedKeySpec(ML_DSA_87_SPKI_HEADER + raw))
    }

    /**
     * Verifies a v1 OR v2 receipt against a published key set. Cutover is by key: a v1 receipt is
     * refused under a key marked [ReceiptKey.receiptVersion] 2, under a non-ES256 key, and under a key
     * valid past [v2CutoverAt]; so a v2 body stripped of its ML-DSA half and re-signed as v1 is
     * rejected even by someone who can forge ES256. Each key must match the role it is resolved for.
     * Validity windows are the key-set loader's concern.
     */
    fun verify(receipt: Map<String, Any>, keys: List<ReceiptKey>, v2CutoverAt: Instant? = null): Boolean = runCatching {
        val byKid = keys.associateBy { it.kid }
        if (byKid.size != keys.size) return@runCatching false
        val esIdentities = keys.filter { it.servesEs256() }.map { it.publicKey.encoded.toList() }
        if (esIdentities.toSet().size != esIdentities.size) return@runCatching false
        val es = byKid[receipt["kid"] as? String] ?: return@runCatching false
        val approvedAt = receiptInstant(receipt["approvedAt"] as? String) ?: return@runCatching false
        if (!es.servesEs256() || !es.validAt(approvedAt)) return@runCatching false
        return@runCatching when (receipt["v"]) {
            ApprovalReceipts.VERSION ->
                v1MaySign(es, keys, v2CutoverAt, receipt["approvedAt"] as? String) && verifyV1(receipt, es.publicKey)
            VERSION -> verifyV2WithKeys(receipt, byKid, es, approvedAt)
            else -> false
        }
    }.getOrDefault(false)

    /**
     * The downgrade guard, fail closed. A set holding any receiptVersion-2 key must publish
     * [v2CutoverAt], or no v1 receipt verifies; with a cutover, a v1 receipt needs an unmarked key
     * whose notAfter is at or before it and an approvedAt strictly before it.
     */
    fun v1MaySign(es: ReceiptKey, keys: List<ReceiptKey>, v2CutoverAt: Instant?, approvedAt: String?): Boolean {
        if (es.receiptVersion != null) return false
        if (v2CutoverAt == null) return keys.none { it.receiptVersion != null }
        val approved = receiptInstant(approvedAt) ?: return false
        return es.notAfter != null && !es.notAfter.isAfter(v2CutoverAt) && approved.isBefore(v2CutoverAt)
    }

    private fun verifyV1(receipt: Map<String, Any>, es256Key: PublicKey): Boolean {
        val es = receipt[SIGNATURE_FIELD] as? String ?: return false
        val body = receipt - SIGNATURE_FIELD
        val ok = body["type"] == ApprovalReceipts.TYPE &&
            body["alg"] == ApprovalReceipts.ALG &&
            body.keys.none { it.startsWith("mlDsa") } &&
            decode(es)?.size == ES256_SIGNATURE_BYTES
        return ok &&
            check("SHA256withECDSA", es256Key, ApprovalReceipts.signingInput(body), ApprovalReceipts.joseToDer(es))
    }

    /**
     * True only when the receipt is a well-formed v2 receipt AND both halves verify over the same
     * bytes under [es256Key] and [mlDsa87Key]. Anything missing, mislabelled, mis-sized or failing is
     * false: there is no partial success on this path, because the JDK always has ML-DSA. Key
     * binding (receiptVersion, roles) is the key-set [verify]'s job, not this overload's.
     */
    fun verify(receipt: Map<String, Any>, es256Key: PublicKey, mlDsa87Key: PublicKey): Boolean = runCatching {
        val body = receipt - SIGNATURE_FIELD - ML_DSA_SIGNATURE_FIELD
        val esRaw = (receipt[SIGNATURE_FIELD] as? String)?.let(::decode)
        val mlRaw = (receipt[ML_DSA_SIGNATURE_FIELD] as? String)?.let(::decode)
        if (!isV2Body(body) || esRaw?.size != ES256_SIGNATURE_BYTES || mlRaw?.size != ML_DSA_87_SIGNATURE_BYTES) {
            return@runCatching false
        }
        if (!isReceiptP256(es256Key)) return@runCatching false
        val input = PREFIX + Jcs.canonicalize(body, maxChars = MAX_SIGNING_INPUT_BYTES - PREFIX.size)
            .toByteArray(Charsets.UTF_8)
        if (input.size > MAX_SIGNING_INPUT_BYTES) return@runCatching false // bytes, not chars
        val esJose = receipt[SIGNATURE_FIELD] as String
        return@runCatching check("SHA256withECDSA", es256Key, input, ApprovalReceipts.joseToDer(esJose)) &&
            check("ML-DSA", mlDsa87Key, input, mlRaw)
    }.getOrDefault(false)

    private fun isV2Body(body: Map<String, Any>): Boolean {
        val kid = body["kid"] as? String
        val mlDsaKid = body["mlDsaKid"] as? String
        return body["type"] == ApprovalReceipts.TYPE &&
            body["v"] == VERSION &&
            body["alg"] == ApprovalReceipts.ALG &&
            body["mlDsaAlg"] == ML_DSA_ALG &&
            !kid.isNullOrEmpty() &&
            !mlDsaKid.isNullOrEmpty() &&
            kid != mlDsaKid &&
            hasRequiredV1Fields(body) &&
            hasValidAuditRef(body["auditRef"] as? Map<*, *>)
    }

    private fun check(alg: String, key: PublicKey, input: ByteArray, signature: ByteArray): Boolean = try {
        Signature.getInstance(alg).run {
            initVerify(key)
            update(input)
            verify(signature)
        }
    } catch (_: SignatureException) {
        false
    } catch (_: java.security.InvalidKeyException) {
        false
    }

    private fun decode(text: String): ByteArray? = if (Regex("[A-Za-z0-9_-]+").matches(text)) {
        runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()
            ?.takeIf { Base64.getUrlEncoder().withoutPadding().encodeToString(it) == text }
    } else {
        null
    }
}

private fun verifyV2WithKeys(
    receipt: Map<String, Any>,
    byKid: Map<String, ReceiptKey>,
    es: ReceiptKey,
    approvedAt: Instant,
): Boolean {
    val ml = byKid[receipt["mlDsaKid"] as? String] ?: return false
    return es.receiptVersion == ApprovalReceiptsV2.VERSION &&
        ml.servesMlDsa87() &&
        ml.validAt(approvedAt) &&
        ApprovalReceiptsV2.verify(receipt, es.publicKey, ml.publicKey)
}

private fun hasRequiredV1Fields(body: Map<String, Any>): Boolean = isUuid(body["receiptId"]) &&
    isUuid(body["proposalId"]) &&
    isUuid(body["grantId"]) &&
    isSha256(body["payloadSha256"]) &&
    (body["mcpClientId"] as? String)?.isNotEmpty() == true &&
    receiptInstant(body["approvedAt"] as? String) != null

private fun hasValidAuditRef(audit: Map<*, *>?): Boolean {
    val seq = audit?.get("seq")
    return (audit?.get("producer") as? String)?.isNotEmpty() == true &&
        (seq is Int && seq > 0 || seq is Long && seq > 0) &&
        isSha256(audit["hash"])
}

private fun isUuid(value: Any?): Boolean = value is String && UUID_REGEX.matches(value)

private fun isSha256(value: Any?): Boolean = value is String && SHA256_REGEX.matches(value)

private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val SHA256_REGEX = Regex("[0-9a-fA-F]{64}")
private val RECEIPT_UTC_REGEX = Regex(
    "[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\\.[0-9]{1,9})?Z",
)

private fun receiptInstant(value: String?): Instant? = if (value != null && RECEIPT_UTC_REGEX.matches(value)) {
    runCatching { Instant.parse(value) }.getOrNull()
} else {
    null
}

/**
 * One entry of the published receipt key set, as the verify path needs it: [alg] is `ES256` or
 * `ML-DSA-87`; [receiptVersion] is 2 on an ES256 key published for v2 (it then never signs v1);
 * [notBefore] and [notAfter] delimit its mandatory validity window; [use] must be `sig` for ML-DSA.
 */
data class ReceiptKey(
    val kid: String,
    val alg: String,
    val publicKey: PublicKey,
    val receiptVersion: Int? = null,
    val notBefore: Instant? = null,
    val notAfter: Instant? = null,
    val use: String? = null,
) {
    /** A full P-256 parameter match, not merely an EC algorithm or equal field size. */
    fun servesEs256(): Boolean = alg == ApprovalReceipts.ALG && isReceiptP256(publicKey)

    /** An ML-DSA key declared ML-DSA-87 for signatures: the only entry that may serve this check. */
    fun servesMlDsa87(): Boolean = alg == ApprovalReceiptsV2.ML_DSA_ALG &&
        use == "sig" &&
        (publicKey.params as? NamedParameterSpec)?.name == ApprovalReceiptsV2.ML_DSA_ALG

    fun validAt(approvedAt: Instant): Boolean = notBefore != null &&
        notAfter != null &&
        notBefore < notAfter &&
        approvedAt >= notBefore &&
        approvedAt < notAfter
}

private val RECEIPT_P256_PARAMS: ECParameterSpec = AlgorithmParameters.getInstance("EC")
    .apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)

// Compared field by field: ECParameterSpec has no equals(), so `==` is identity and only holds
// while the provider happens to hand out one shared instance.
private fun isReceiptP256(key: PublicKey): Boolean = (key as? ECPublicKey)?.params?.let {
    it.curve == RECEIPT_P256_PARAMS.curve &&
        it.generator == RECEIPT_P256_PARAMS.generator &&
        it.order == RECEIPT_P256_PARAMS.order &&
        it.cofactor == RECEIPT_P256_PARAMS.cofactor
} == true
