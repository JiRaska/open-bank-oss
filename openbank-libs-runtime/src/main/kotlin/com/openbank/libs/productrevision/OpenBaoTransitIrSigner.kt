// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision

import com.openbank.libs.security.OpenBaoTokenSource
import com.openbank.libs.security.OpenBaoTransport
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * [IrSignerPort] and [IrSignatureVerifierPort] over OpenBao Transit `sign` / `verify` on a
 * dedicated asymmetric key (ADR-0352 §4; the ADR-0262 Transit pattern, lifted from
 * [com.openbank.libs.security.OpenBaoTransitFieldProtector]). Plain `java.net.http`, no Vault SDK.
 *
 * **A plain class, deliberately not a CDI bean** (ADR-0320 classpath-guard rule 1): product-catalog
 * produces one from its own `src/main`; a consumer that only verifies produces one whose token is
 * granted `verify` and nothing else.
 *
 * - The signed input is the [RevisionIdentity.signingInput] envelope, base64-encoded for Transit, with
 *   `hash_algorithm=sha2-256`; Transit's own `vault:v<N>:…` signature string is stored verbatim as
 *   [IrSignature.signature], so key rotation keeps older revisions verifiable by their version.
 * - **Policy.** The PUBLISH identity gets `update` on `transit/sign/<key>`; every consumer gets
 *   `update` on `transit/verify/<key>` only. Neither gets `create` on `transit/keys` — with it, a
 *   mistyped key name upserts a fresh key and signs under it. Key type `ed25519` or `ecdsa-p256`.
 * - A 403 invalidates the token at the [OpenBaoTokenSource] and retries ONCE; a second 403 fails
 *   closed. Every non-200, timeout, I/O error or malformed response throws [IrSigningException];
 *   [verify] never throws for a WRONG signature (it returns false) but does for an UNAVAILABLE
 *   OpenBao, because "could not check" must not read as "checked and failed".
 */
class OpenBaoTransitIrSigner(
    private val transport: OpenBaoTransport,
    private val keyName: String,
    private val tokenSource: OpenBaoTokenSource,
    private val transitMount: String = "transit",
    private val objectMapper: ObjectMapper = ObjectMapper(),
) : IrSignerPort,
    IrSignatureVerifierPort {

    private val transit = TransitExchange(transport, keyName, tokenSource, transitMount, objectMapper)

    override fun sign(identity: RevisionIdentity): IrSignature {
        val data = exchange("sign", mapOf("input" to input(identity), "hash_algorithm" to HASH_ALGORITHM))
        val sig = data["signature"]?.takeIf { it.isTextual }?.asText()
            ?: throw IrSigningException("Transit sign for key '$keyName' returned no signature")
        if (!TRANSIT_SIGNATURE.matches(sig)) {
            throw IrSigningException("Transit sign for key '$keyName' returned a malformed signature")
        }
        return IrSignature(keyName, ALGORITHM, sig)
    }

    override fun verify(identity: RevisionIdentity, signature: IrSignature): Boolean {
        if (signature.algorithm != ALGORITHM || signature.keyId != keyName) return false
        if (!TRANSIT_SIGNATURE.matches(signature.signature)) return false
        val data = exchange(
            "verify",
            mapOf(
                "input" to input(identity),
                "signature" to signature.signature,
                "hash_algorithm" to HASH_ALGORITHM,
            ),
        )
        val valid = data["valid"]
        if (valid == null || !valid.isBoolean) {
            throw IrSigningException("Transit verify for key '$keyName' returned no verdict")
        }
        return valid.asBoolean()
    }

    private fun input(identity: RevisionIdentity): String = Base64.getEncoder().encodeToString(identity.signingInput())

    private fun exchange(operation: String, fields: Map<String, String>): JsonNode = transit.call(operation, fields)

    companion object {
        const val ALGORITHM = "openbao-transit"
        private const val HASH_ALGORITHM = "sha2-256"
        private val TRANSIT_SIGNATURE = Regex("^vault:v[0-9]+:[A-Za-z0-9+/=_-]+$")
    }
}

/**
 * One Transit `POST v1/<mount>/<operation>/<key>` with the 403-retry-once rule shared by the
 * classical and the ML-DSA-87 signer. Every non-200, I/O error or response without `data` throws
 * [IrSigningException]; the message names the operation and key, never the body.
 */
internal class TransitExchange(
    private val transport: OpenBaoTransport,
    private val keyName: String,
    private val tokenSource: OpenBaoTokenSource,
    private val transitMount: String,
    private val objectMapper: ObjectMapper,
) {
    init {
        require(PATH_SEGMENT.matches(keyName)) { "invalid Transit key name" }
        require(PATH_SEGMENT.matches(transitMount)) { "invalid Transit mount" }
    }

    fun call(operation: String, fields: Map<String, String>): JsonNode {
        val body = objectMapper.writeValueAsString(fields)
        var token = tokenSource.token()
        var response = send(operation, body, token)
        if (response.statusCode() == HTTP_FORBIDDEN) {
            tokenSource.invalidate(token)
            token = tokenSource.token()
            response = send(operation, body, token)
        }
        if (response.statusCode() != HTTP_OK) fail(operation, "HTTP ${response.statusCode()}")
        val data = try {
            objectMapper.readTree(response.body())?.get("data")
        } catch (e: JacksonException) {
            // Jackson 3 parse errors are unchecked; readTree(String) never throws IOException.
            fail(operation, "malformed JSON", e)
        }
        return data ?: fail(operation, "no data")
    }

    private fun fail(operation: String, what: String, cause: Throwable? = null): Nothing =
        throw IrSigningException("Transit $operation for key '$keyName' failed: $what", cause)

    @Suppress("TooGenericExceptionCaught")
    private fun send(operation: String, body: String, token: String): HttpResponse<String> = try {
        val request = HttpRequest.newBuilder()
            .uri(transport.uri("v1/$transitMount/$operation/$keyName"))
            .timeout(transport.requestTimeout)
            .header("Content-Type", "application/json")
            .header("X-Vault-Token", token)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        transport.send(request)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IrSigningException("Transit $operation for key '$keyName' interrupted", e)
    } catch (e: Exception) {
        throw IrSigningException("Transit $operation for key '$keyName' failed: ${e.javaClass.simpleName}", e)
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_FORBIDDEN = 403
        val PATH_SEGMENT = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$")
    }
}

// ---------------------------------------------------------------------------------------------
// ADR-0403 D5: the additive ML-DSA-87 half of a product IR revision signature.
// ---------------------------------------------------------------------------------------------

/**
 * The ML-DSA-87 half of a dual IR revision signature (ADR-0403 D5), over the SAME
 * [RevisionIdentity.signingInput] envelope as the classical [IrSignature]. Additive: the classical
 * half is unchanged, so a verifier that does not know this type keeps verifying exactly as before.
 *
 * [signature] is base64 of the raw FIPS 204 signature, exactly [IrMlDsa87.SIGNATURE_BYTES] bytes;
 * [keyId] names the ML-DSA key so a verifier looks its public key up in its CONFIGURED trusted set.
 */
data class MlDsaIrSignature(val keyId: String, val signature: String) {
    init {
        require(keyId.isNotBlank()) { "ML-DSA keyId must not be blank" }
        require(signature.isNotBlank()) { "ML-DSA signature must not be blank" }
    }

    override fun toString(): String = "MlDsaIrSignature(keyId=$keyId)"
}

/** Produces the ML-DSA-87 half. Every implementation self-verifies before returning (ADR-0403 D5). */
fun interface MlDsaIrSignerPort {
    fun signMlDsa(identity: RevisionIdentity): MlDsaIrSignature
}

/** Pure FIPS 204 ML-DSA-87 with an empty context, on the JDK provider (JEP 497). */
object IrMlDsa87 {
    /** FIPS 204 ML-DSA-87 signature length. Anything else is refused before any verify call. */
    const val SIGNATURE_BYTES = 4627

    /** The OpenBao Transit key type (OpenBao 2.7.0+, Transit `mldsa-87`). */
    const val TRANSIT_KEY_TYPE = "mldsa-87"
    const val PARAMETER_SET = "ML-DSA-87"

    /** FIPS 204 ML-DSA-87 raw public key length, the form OpenBao Transit reports as `public_key`. */
    const val PUBLIC_KEY_BYTES = 2592

    /** DER prefix of an ML-DSA-87 SubjectPublicKeyInfo (OID 2.16.840.1.101.3.4.3.19) before the raw key. */
    private val SPKI_PREFIX = java.util.HexFormat.of().parseHex("30820a32300b060960864801650304031303820a2100")

    /**
     * Parses a base64 ML-DSA-87 public key — either the raw 2592-byte FIPS 204 encoding that OpenBao
     * Transit reports (`transit/keys/<key>` → `public_key`) or an X.509 SubjectPublicKeyInfo — and
     * refuses any key that is not ML-DSA-87: a mis-provisioned ML-DSA-44/65 key, or another family,
     * fails here with a precise message.
     */
    fun publicKey(base64Key: String): PublicKey {
        val bytes = try {
            Base64.getDecoder().decode(base64Key.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("ML-DSA public key is not valid base64", e)
        }
        val spki = if (bytes.size == PUBLIC_KEY_BYTES) SPKI_PREFIX + bytes else bytes
        val key = try {
            KeyFactory.getInstance("ML-DSA").generatePublic(X509EncodedKeySpec(spki))
        } catch (e: java.security.GeneralSecurityException) {
            throw IllegalArgumentException("ML-DSA public key is not a valid ML-DSA-87 key", e)
        }
        requireMlDsa87(key)
        return key
    }

    /** Fails unless [key] is an ML-DSA-87 public key. */
    fun requireMlDsa87(key: PublicKey) {
        require(parameterSet(key) == PARAMETER_SET) { "ML-DSA key must be $PARAMETER_SET" }
    }

    // The JDK reports algorithm "ML-DSA" for every set; the parameter set lives in the key params.
    private fun parameterSet(key: PublicKey): String? =
        ((key as? java.security.AsymmetricKey)?.params as? NamedParameterSpec)?.name

    /**
     * True only for a well-formed base64 signature of exactly [SIGNATURE_BYTES] that verifies over
     * [input] under [key]. Never throws: a malformed or wrong-length signature is simply false.
     */
    fun verifies(key: PublicKey, input: ByteArray, signatureBase64: String): Boolean = runCatching {
        val raw = Base64.getDecoder().decode(signatureBase64)
        if (raw.size != SIGNATURE_BYTES) return false
        Signature.getInstance(PARAMETER_SET).run {
            initVerify(key)
            update(input)
            verify(raw)
        }
    }.getOrDefault(false)

    internal fun sign(key: PrivateKey, input: ByteArray): ByteArray = Signature.getInstance(PARAMETER_SET).run {
        initSign(key)
        update(input)
        sign()
    }

    /** A fresh in-memory ML-DSA-87 key pair (dev/test signers only). */
    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance(PARAMETER_SET).generateKeyPair()
}

/**
 * Domain-separated boot probe input. It is never a [RevisionIdentity] envelope (that is canonical
 * JSON starting with `{`), so a probe signature cannot be presented as a revision signature.
 */
internal val ML_DSA_BOOT_PROBE: ByteArray = "openbank.product-revision-signature.ml-dsa-boot-probe.v1".toByteArray()

/**
 * [MlDsaIrSignerPort] over OpenBao Transit `sign` on a dedicated `mldsa-87` key (OpenBao 2.7.0+,
 * pure ML-DSA, empty context; no `hash_algorithm`, no prehash). The custody is the same as the
 * classical half: a non-exportable Transit key, `update` on `transit/sign/<key>` and nothing else.
 *
 * - [trustedPublicKey] is the key's ML-DSA-87 public key FROM CONFIGURATION, never fetched from
 *   OpenBao at runtime: every signature is verified locally under it BEFORE it is returned
 *   (self-verify), so a wrong-type key, a swapped key or a corrupted response never reaches the
 *   database.
 * - [bootProbe] signs [ML_DSA_BOOT_PROBE] and self-verifies it; product-catalog calls it at startup
 *   when the dual format is selected, which validates the Transit key's TYPE (an ed25519 or
 *   ML-DSA-44/65 key cannot produce a 4627-byte signature that verifies under an ML-DSA-87 key)
 *   with the sign-only policy — no `read` on `transit/keys` is needed.
 */
class OpenBaoTransitMlDsaIrSigner(
    transport: OpenBaoTransport,
    private val keyName: String,
    tokenSource: OpenBaoTokenSource,
    private val trustedPublicKey: PublicKey,
    transitMount: String = "transit",
    objectMapper: ObjectMapper = ObjectMapper(),
) : MlDsaIrSignerPort {

    private val transit = TransitExchange(transport, keyName, tokenSource, transitMount, objectMapper)

    init {
        IrMlDsa87.requireMlDsa87(trustedPublicKey)
    }

    override fun signMlDsa(identity: RevisionIdentity): MlDsaIrSignature =
        MlDsaIrSignature(keyName, signVerified(identity.signingInput()))

    /** Validates the Transit key at boot: type ML-DSA-87 and matching [trustedPublicKey]. */
    fun bootProbe() {
        signVerified(ML_DSA_BOOT_PROBE)
    }

    private fun signVerified(input: ByteArray): String {
        val data = transit.call("sign", mapOf("input" to Base64.getEncoder().encodeToString(input)))
        val transitSig = data["signature"]?.takeIf { it.isTextual }?.asText()
            ?: reject("returned no signature")
        val match = TRANSIT_SIGNATURE.matchEntire(transitSig) ?: reject("returned a malformed signature")
        val raw = runCatching { Base64.getDecoder().decode(match.groupValues[1]) }
            .getOrElse { reject("returned a malformed signature", it) }
        if (raw.size != IrMlDsa87.SIGNATURE_BYTES) {
            reject(
                "produced a ${raw.size}-byte signature, not ML-DSA-87 (${IrMlDsa87.SIGNATURE_BYTES}); " +
                    "is it type ${IrMlDsa87.TRANSIT_KEY_TYPE}?",
            )
        }
        val b64 = Base64.getEncoder().encodeToString(raw)
        if (!IrMlDsa87.verifies(trustedPublicKey, input, b64)) {
            reject("signature does not verify under the configured public key")
        }
        return b64
    }

    private fun reject(what: String, cause: Throwable? = null): Nothing =
        throw IrSigningException("Transit sign for ML-DSA key '$keyName' $what", cause)

    private companion object {
        val TRANSIT_SIGNATURE = Regex("^vault:v[0-9]+:([A-Za-z0-9+/=]+)$")
    }
}

/**
 * In-memory ML-DSA-87 signer for dev and test launch modes only (the classical half there is HMAC,
 * which product-catalog already refuses outside dev/test). Self-verifies like the Transit signer.
 */
class LocalMlDsaIrSigner(private val keyId: String, private val keyPair: KeyPair = IrMlDsa87.generateKeyPair()) :
    MlDsaIrSignerPort {
    init {
        require(keyId.isNotBlank()) { "keyId must not be blank" }
        IrMlDsa87.requireMlDsa87(keyPair.public)
    }

    val publicKey: PublicKey get() = keyPair.public

    override fun signMlDsa(identity: RevisionIdentity): MlDsaIrSignature {
        val input = identity.signingInput()
        val b64 = Base64.getEncoder().encodeToString(IrMlDsa87.sign(keyPair.private, input))
        if (!IrMlDsa87.verifies(keyPair.public, input, b64)) {
            throw IrSigningException("local ML-DSA signature for key '$keyId' failed self-verification")
        }
        return MlDsaIrSignature(keyId, b64)
    }
}

/**
 * The data-derived half of the ADR-0403 D5 cutover: the lowest revision number of [productCode]
 * known to carry an ML-DSA half, or null when none does. Once a product has a dual revision, every
 * LATER revision of it must be dual too; a configuration rollback cannot make one acceptable again.
 */
fun interface IrMlDsaCutover {
    fun firstDualRevisionNumber(productCode: String): Long?

    companion object {
        val NONE = IrMlDsaCutover { null }
    }
}

/**
 * An in-memory [IrMlDsaCutover] that ratchets down as dual revisions are observed (never up), for a
 * consumer that sees revisions one by one. It is EMPTY on every boot, so a restart forgets the
 * cutover until a dual revision is seen again: it is defence in depth only. The mandatory control
 * for a consumer is the key marker (`dualRequiredKeyIds`), which comes from configuration and
 * survives a restart. A consumer with a store should derive the cutover from it instead (the lowest
 * revision number per product that carries an ML-DSA half).
 */
class ObservedIrMlDsaCutover : IrMlDsaCutover {
    private val first = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun observeDual(identity: RevisionIdentity) {
        first.merge(identity.productCode, identity.revisionNumber, ::minOf)
    }

    override fun firstDualRevisionNumber(productCode: String): Long? = first[productCode]
}

/** One verdict of [DualIrSignatureVerifier]; every non-valid reason is its own value. */
enum class DualIrVerdict(val valid: Boolean) {
    /** Classical and ML-DSA-87 halves both verify. */
    VALID_DUAL(true),

    /** Classical half verifies; no ML-DSA half, and neither the key marker nor the cutover requires one. */
    VALID_CLASSICAL(true),

    BROKEN_CLASSICAL(false),

    /** An ML-DSA half is present but names a key that is not in the configured trusted set. */
    BROKEN_ML_DSA_UNTRUSTED(false),

    /** An ML-DSA half is present and does not verify (wrong bytes, wrong length, wrong key). */
    BROKEN_ML_DSA_INVALID(false),

    /** No ML-DSA half although the classical key is a dual-required key marker. */
    BROKEN_ML_DSA_MISSING_KEY_MARKER(false),

    /** No ML-DSA half although an EARLIER revision of the same product is dual (data-derived cutover). */
    BROKEN_ML_DSA_MISSING_CUTOVER(false),

    /** No signature at all. Never valid, before or after the cutover. */
    BROKEN_UNSIGNED(false),
}

/**
 * Verifies a product IR revision signature with its optional ML-DSA-87 half (ADR-0403 D5).
 *
 * - The classical half is checked by [classical] exactly as before; a revision signed before the
 *   cutover (no ML-DSA half, classical key not a marker, no earlier dual revision) still verifies.
 * - A PRESENT ML-DSA half must verify under a key from [trustedMlDsaKeys], which comes from
 *   configuration only (never from the signature or from OpenBao); otherwise BROKEN, even when the
 *   classical half is valid — a half that does not verify is never ignored.
 * - An ABSENT ML-DSA half is BROKEN when the classical key id is in [dualRequiredKeyIds] (the key
 *   marker: a FRESH classical key provisioned for the dual format), or when [cutover] reports an
 *   earlier dual revision of the same product (stripping the half is detectable from the data).
 * - A revision with no signature at all is [DualIrVerdict.BROKEN_UNSIGNED], whatever the cutover.
 *
 * No consumer calls this yet: billing, interest and simulation still verify the classical half
 * only, so consumer enforcement of the ML-DSA half is pending (#18533).
 */
class DualIrSignatureVerifier(
    private val classical: IrSignatureVerifierPort,
    trustedMlDsaKeys: Map<String, PublicKey>,
    dualRequiredKeyIds: Set<String> = emptySet(),
    private val cutover: IrMlDsaCutover = IrMlDsaCutover.NONE,
) {
    private val trusted: Map<String, PublicKey> = trustedMlDsaKeys.toMap().onEach { (id, key) ->
        require(id.isNotBlank()) { "trusted ML-DSA key id must not be blank" }
        IrMlDsa87.requireMlDsa87(key)
    }
    private val dualRequired: Set<String> = dualRequiredKeyIds.toSet()

    /** Throws [IrSigningException] only when the CLASSICAL verifier cannot answer (unavailable). */
    fun verify(identity: RevisionIdentity, signature: IrSignature?, mlDsa: MlDsaIrSignature?): DualIrVerdict {
        if (signature == null) return DualIrVerdict.BROKEN_UNSIGNED
        if (!classical.verify(identity, signature)) return DualIrVerdict.BROKEN_CLASSICAL
        if (mlDsa != null) {
            val key = trusted[mlDsa.keyId] ?: return DualIrVerdict.BROKEN_ML_DSA_UNTRUSTED
            return if (IrMlDsa87.verifies(key, identity.signingInput(), mlDsa.signature)) {
                DualIrVerdict.VALID_DUAL
            } else {
                DualIrVerdict.BROKEN_ML_DSA_INVALID
            }
        }
        if (signature.keyId in dualRequired) return DualIrVerdict.BROKEN_ML_DSA_MISSING_KEY_MARKER
        val first = cutover.firstDualRevisionNumber(identity.productCode)
        if (first != null && identity.revisionNumber > first) return DualIrVerdict.BROKEN_ML_DSA_MISSING_CUTOVER
        return DualIrVerdict.VALID_CLASSICAL
    }
}
