// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision

import java.security.PublicKey

/**
 * The consumer side of ADR-0403 D5 (#18533): verifies a product IR revision signature under ANY of
 * several accepted classical keys, and enforces the ML-DSA-87 half through [DualIrSignatureVerifier].
 *
 * - [classicalByKeyId] maps each accepted classical key id to the verifier for that key (OpenBao
 *   Transit `verify` on that key, or HMAC in dev/test). A signature naming any other key id is
 *   invalid, never routed to a default.
 * - A PRESENT ML-DSA half must verify under a key from [trustedMlDsaKeys] (configuration only).
 * - An ABSENT ML-DSA half is invalid when the classical key id is in [dualRequiredKeyIds] (the key
 *   marker: a fresh classical key provisioned only for the dual format, so a revision signed with it
 *   but stripped of its ML-DSA half is a downgrade), or when an earlier revision of the same product
 *   was seen dual. That cutover is in memory; a consumer with a store re-seeds it with [seedCutover]
 *   before verifying, so a restart does not forget it.
 * - A key in [classicalOnlyKeyIds] (the legacy key) stays valid classical-only. Every accepted key must be in
 *   one of the two sets: an accepted key that is neither is refused at construction, because a revision
 *   signed under it and stripped of its ML-DSA half would silently verify as classical. For the same reason
 *   a key in both sets is refused, and so are trusted ML-DSA keys with no dual-required key (a half-finished
 *   dual configuration that would enforce nothing).
 *
 * [PinnedRevisionLoader] recognises this type and passes the copy's ML-DSA half to [verdict]; through
 * the plain [IrSignatureVerifierPort.verify] the half is taken as absent: a dual-required key is then
 * refused, but for a classical-only key a present BAD half goes unseen, so a caller that holds a half must
 * use [verdict].
 */
class ConsumerIrSignatureVerifier(
    classicalByKeyId: Map<String, IrSignatureVerifierPort>,
    trustedMlDsaKeys: Map<String, PublicKey>,
    dualRequiredKeyIds: Set<String>,
    classicalOnlyKeyIds: Set<String>,
) : IrSignatureVerifierPort {

    /** No classical-only key: every accepted key must be dual-required. */
    constructor(
        classicalByKeyId: Map<String, IrSignatureVerifierPort>,
        trustedMlDsaKeys: Map<String, PublicKey> = emptyMap(),
        dualRequiredKeyIds: Set<String> = emptySet(),
    ) : this(classicalByKeyId, trustedMlDsaKeys, dualRequiredKeyIds, emptySet())

    private val classical: Map<String, IrSignatureVerifierPort> = classicalByKeyId.toMap()
    private val cutover = ObservedIrMlDsaCutover()
    private val dual: DualIrSignatureVerifier

    init {
        require(classical.isNotEmpty()) { "at least one accepted classical key id is required" }
        require(classical.keys.none { it.isBlank() }) { "accepted classical key ids must not be blank" }
        require(dualRequiredKeyIds.all { it in classical }) {
            "every dual-required key id must also be an accepted key id"
        }
        val unmarked = classical.keys - dualRequiredKeyIds - classicalOnlyKeyIds
        require(unmarked.isEmpty()) {
            "accepted key ids $unmarked are neither dual-required nor the classical-only legacy key: a revision " +
                "stripped of its ML-DSA-87 half would verify under them"
        }
        require(dualRequiredKeyIds.none { it in classicalOnlyKeyIds }) {
            "key ids ${dualRequiredKeyIds intersect classicalOnlyKeyIds} are both dual-required and classical-only"
        }
        require(trustedMlDsaKeys.isEmpty() || dualRequiredKeyIds.isNotEmpty()) {
            "trusted ML-DSA-87 keys are configured but no accepted key id is dual-required: " +
                "a revision stripped of its ML-DSA-87 half would verify"
        }
        require(dualRequiredKeyIds.isEmpty() || trustedMlDsaKeys.isNotEmpty()) {
            "dual-required key ids need at least one trusted ML-DSA-87 public key, " +
                "or every revision signed under them would verify BROKEN"
        }
        dual = DualIrSignatureVerifier(
            classical = { identity, signature -> classical[signature.keyId]?.verify(identity, signature) ?: false },
            trustedMlDsaKeys = trustedMlDsaKeys,
            dualRequiredKeyIds = dualRequiredKeyIds,
            cutover = cutover,
        )
    }

    /** The accepted classical key ids, for a boot log line. */
    val acceptedKeyIds: Set<String> get() = classical.keys

    /** Throws [IrSigningException] only when the classical verifier cannot answer (unavailable). */
    fun verdict(identity: RevisionIdentity, signature: IrSignature, mlDsa: MlDsaIrSignature?): DualIrVerdict =
        dual.verify(identity, signature, mlDsa).also {
            if (it == DualIrVerdict.VALID_DUAL) cutover.observeDual(identity)
        }

    /**
     * Restores the cutover from the consumer's store: [firstDualRevisionNumber] is the lowest revision number
     * of [productCode] it holds with a VERIFIED ML-DSA half. Only ever lowers the remembered number.
     */
    fun seedCutover(productCode: String, firstDualRevisionNumber: Long) =
        cutover.observeDual(productCode, firstDualRevisionNumber)

    override fun verify(identity: RevisionIdentity, signature: IrSignature): Boolean =
        verdict(identity, signature, null).valid

    companion object {
        /**
         * The ML-DSA half as product-catalog serves it (`irSignature.mlDsaKeyId` / `mlDsaSignature`, both or
         * neither). Both absent = null; exactly one present (or a blank one) throws [IllegalArgumentException]:
         * a half-present pair is malformed, never silently read as "no half".
         */
        fun mlDsaHalf(keyId: String?, signature: String?): MlDsaIrSignature? = when {
            keyId == null && signature == null -> null
            keyId.isNullOrBlank() || signature.isNullOrBlank() ->
                throw IllegalArgumentException("ML-DSA half must carry both mlDsaKeyId and mlDsaSignature")
            else -> MlDsaIrSignature(keyId, signature)
        }

        /** Parses a comma-separated key id list; blanks are dropped. */
        fun parseKeyIds(csv: String?): Set<String> =
            csv.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toCollection(LinkedHashSet())

        /**
         * Parses `id:base64,id:base64` — each an ML-DSA-87 public key (raw FIPS 204 or SPKI, base64).
         * Base64 never contains `:` or `,`, so the encoding is unambiguous. A malformed entry throws.
         */
        fun parseTrustedMlDsaKeys(spec: String?): Map<String, PublicKey> =
            spec.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
                val sep = entry.indexOf(':')
                require(sep > 0 && sep < entry.length - 1) { "trusted ML-DSA key entry must be <keyId>:<base64>" }
                entry.substring(0, sep).trim() to IrMlDsa87.publicKey(entry.substring(sep + 1))
            }.also { pairs ->
                require(pairs.map { it.first }.toSet().size == pairs.size) { "trusted ML-DSA key ids must be unique" }
            }.toMap()
    }
}
