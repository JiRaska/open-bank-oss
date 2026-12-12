// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.signing

import com.openbank.audit.application.MlDsa87
import com.openbank.audit.application.port.out.AnchorSignature
import com.openbank.audit.application.port.out.MlDsaAnchorSigner
import com.openbank.audit.application.port.out.MlDsaAnchorTrust
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.DescribeKeyRequest
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest
import software.amazon.awssdk.services.kms.model.KeySpec
import software.amazon.awssdk.services.kms.model.KeyUsageType
import software.amazon.awssdk.services.kms.model.MessageType
import software.amazon.awssdk.services.kms.model.SignRequest
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Development and test ML-DSA-87 anchor signer (JDK 24+, JEP 497): a software key generated at boot
 * and never persisted. Selected only outside the NORMAL launch mode; it trusts only its own key.
 */
class LocalMlDsaAnchorSigner(private val keyPair: KeyPair = generate()) :
    MlDsaAnchorSigner,
    MlDsaAnchorTrust {
    override val keyId: String = "local-mldsa-" + MessageDigest.getInstance("SHA-256")
        .digest(keyPair.public.encoded).take(KID_BYTES).joinToString("") { "%02x".format(it) }

    override fun sign(input: ByteArray): AnchorSignature {
        require(input.size <= MlDsa87.MAX_RAW_MESSAGE_BYTES) { "ML-DSA anchor input exceeds the RAW limit" }
        val signature = Signature.getInstance("ML-DSA-87").run {
            initSign(keyPair.private)
            update(input)
            sign()
        }
        return AnchorSignature(Base64.getEncoder().encodeToString(signature), keyId)
    }

    override fun publicKeyDer(keyId: String): ByteArray? = if (keyId == this.keyId) keyPair.public.encoded else null

    override val trustsAnyKey: Boolean = true

    companion object {
        private const val KID_BYTES = 8

        fun generate(): KeyPair = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair()
    }
}

/**
 * The managed ML-DSA-87 anchor signer (ADR-0403 D5): key spec ML_DSA_87, signing algorithm
 * ML_DSA_SHAKE_256, MessageType RAW. `EXTERNAL_MU` is never sent: the anchor input is the 64-byte
 * hex digest, far below the 4,096-byte RAW limit, and an oversized input is refused here rather
 * than silently switching mode.
 */
class KmsMlDsaAnchorSigner(private val kms: KmsClient, override val keyId: String) : MlDsaAnchorSigner {

    override fun sign(input: ByteArray): AnchorSignature {
        require(input.size <= MlDsa87.MAX_RAW_MESSAGE_BYTES) { "ML-DSA anchor input exceeds the RAW limit" }
        val response = kms.sign(
            SignRequest.builder()
                .keyId(keyId)
                .message(SdkBytes.fromByteArray(input))
                .messageType(MessageType.RAW)
                .signingAlgorithm(SigningAlgorithmSpec.ML_DSA_SHAKE_256)
                .build(),
        )
        return AnchorSignature(
            value = Base64.getEncoder().encodeToString(response.signature().asByteArray()),
            keyId = requireNotNull(response.keyId()) { "KMS Sign response omitted its key id" },
        )
    }

    /** Boot-time check: the configured key must be an enabled ML-DSA-87 sign/verify key. */
    fun validate() {
        val meta = kms.describeKey(DescribeKeyRequest.builder().keyId(keyId).build()).keyMetadata()
        require(meta.keySpec() == KeySpec.ML_DSA_87) { "audit anchor ML-DSA key must be ML_DSA_87" }
        require(meta.keyUsage() == KeyUsageType.SIGN_VERIFY) { "audit anchor ML-DSA key must be SIGN_VERIFY" }
        require(meta.enabled() == true) { "audit anchor ML-DSA key is disabled" }
        require(SigningAlgorithmSpec.ML_DSA_SHAKE_256 in meta.signingAlgorithms()) {
            "audit anchor ML-DSA key must support ML_DSA_SHAKE_256"
        }
    }
}

/**
 * Trusted ML-DSA-87 anchor keys held in KMS, keyed by their resolved ARNs (the id KMS returns from
 * Sign and so the one recorded on anchors). Only those ARNs are ever looked up; the public key is
 * fetched once and verification is local, so the workload needs no `kms:Verify` for this key.
 */
class KmsMlDsaAnchorTrust(private val kms: KmsClient, private val trustedArns: Set<String>) : MlDsaAnchorTrust {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    override val trustsAnyKey: Boolean get() = trustedArns.isNotEmpty()

    override fun publicKeyDer(keyId: String): ByteArray? {
        if (keyId !in trustedArns) return null
        return cache.computeIfAbsent(keyId) {
            kms.getPublicKey(GetPublicKeyRequest.builder().keyId(it).build()).publicKey().asByteArray()
        }.copyOf()
    }
}
