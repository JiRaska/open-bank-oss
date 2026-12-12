// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Local ML-DSA-87 verification (JDK 24+, JEP 497); pure FIPS 204 with an empty context. */
object MlDsa87 {
    /** FIPS 204 ML-DSA-87 signature length in bytes. */
    const val SIGNATURE_BYTES = 4627

    /** KMS `ML_DSA_SHAKE_256` with `MessageType: RAW` accepts at most 4,096 bytes (ADR-0403 D2). */
    const val MAX_RAW_MESSAGE_BYTES = 4096

    /**
     * True only for a well-formed base64 signature of exactly [SIGNATURE_BYTES] that verifies over
     * [input] under [spkiDer]. The `ML-DSA-87` algorithm name pins the parameter set: a key of any
     * other set (ML-DSA-44/65) or another family is refused at init and so reported as false.
     */
    fun verifies(spkiDer: ByteArray, input: ByteArray, signatureB64: String): Boolean = runCatching {
        val signature = Base64.getDecoder().decode(signatureB64)
        if (signature.size != SIGNATURE_BYTES) return false
        val key = KeyFactory.getInstance("ML-DSA").generatePublic(X509EncodedKeySpec(spkiDer))
        Signature.getInstance("ML-DSA-87").run {
            initVerify(key)
            update(input)
            verify(signature)
        }
    }.getOrDefault(false)
}
