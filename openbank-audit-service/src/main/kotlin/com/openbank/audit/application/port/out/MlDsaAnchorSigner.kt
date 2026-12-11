// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application.port.out

/**
 * The ML-DSA-87 half of a dual-signed audit anchor (ADR-0403 D2/D5). It signs the SAME bytes as
 * the classical [AnchorSigner] (the UTF-8 anchor digest), in the pure FIPS 204 form with an empty
 * context, and never through a pre-hash or `EXTERNAL_MU`.
 */
interface MlDsaAnchorSigner {
    /** The configured key reference (an alias or ARN); the IMMUTABLE id is returned by [sign]. */
    val keyId: String

    /** Returns the base64 raw 4,627-byte signature and the immutable key id that produced it. */
    fun sign(input: ByteArray): AnchorSignature
}

/**
 * The ML-DSA-87 public keys this runtime trusts for verification. Pinned by configuration, never
 * by the anchor row: a key id read from the database is a claim, and an attacker who can edit the
 * row could otherwise point it at a key of their own.
 */
interface MlDsaAnchorTrust {
    /** DER SubjectPublicKeyInfo of a trusted ML-DSA-87 key, or null when [keyId] is not trusted. */
    fun publicKeyDer(keyId: String): ByteArray?

    /** False when no ML-DSA key at all is trusted, so every stored dual anchor would read BROKEN. */
    val trustsAnyKey: Boolean

    companion object {
        val NONE: MlDsaAnchorTrust = object : MlDsaAnchorTrust {
            override fun publicKeyDer(keyId: String): ByteArray? = null
            override val trustsAnyKey: Boolean = false
        }
    }
}

/**
 * How anchors are signed and judged with respect to ML-DSA-87 (ADR-0403 D3 for anchors).
 *
 * [signer] is non-null exactly when new anchors are dual-signed (`openbank.audit.anchor.format=dual`).
 * [dualRequiredKeyIds] is the key marker: a classical key id listed there may only ever appear on an
 * anchor that ALSO carries a valid ML-DSA half, so stripping the half is detected by the key, never
 * by a timestamp inside the signed body. Classical keys not listed keep verifying classical-only.
 */
data class AnchorPq(val signer: MlDsaAnchorSigner?, val trust: MlDsaAnchorTrust, val dualRequiredKeyIds: Set<String>) {
    companion object {
        val CLASSICAL = AnchorPq(null, MlDsaAnchorTrust.NONE, emptySet())
    }
}
