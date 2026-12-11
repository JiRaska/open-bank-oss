// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.MlDsaReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkException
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
import java.security.Signature

/**
 * Development and test ML-DSA-87 signer (JDK 24+, JEP 497): a software key generated at boot and
 * never persisted, exactly like [LocalReceiptSigner]. Never selected outside dev/test.
 */
class LocalMlDsaReceiptSigner(private val keyPair: KeyPair = generate()) : MlDsaReceiptSigner {
    override val kid: String = kidOf("local-mldsa", keyPair.public.encoded)

    override fun sign(input: ByteArray): ByteArray = Signature.getInstance(ALG).run {
        initSign(keyPair.private)
        update(input)
        sign()
    }

    override fun publicKeyDer(): ByteArray = keyPair.public.encoded

    companion object {
        private const val ALG = "ML-DSA"

        fun generate(): KeyPair = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair()
    }
}

/**
 * The managed ML-DSA-87 signer (ADR-0403 D3 step 2): key spec ML_DSA_87, SigningAlgorithm
 * ML_DSA_SHAKE_256, MessageType RAW. EXTERNAL_MU is never used: the v2 signing input is capped at
 * 4096 bytes precisely so the whole message can be sent RAW.
 */
class KmsMlDsaReceiptSigner(private val kms: KmsClient, private val keyId: String) : MlDsaReceiptSigner {
    private val spki: ByteArray by lazy {
        try {
            kms.getPublicKey(GetPublicKeyRequest.builder().keyId(keyId).build()).publicKey().asByteArray()
        } catch (e: SdkException) {
            throw ReceiptSignerUnavailableException("signer_unavailable: ${e.javaClass.simpleName}", e)
        }
    }

    /** Derived from the key itself, with a prefix of its own, so it can never equal the ES256 kid. */
    override val kid: String get() = kidOf("kms-mldsa", spki)

    override fun sign(input: ByteArray): ByteArray = try {
        kms.sign(
            SignRequest.builder()
                .keyId(keyId)
                .message(SdkBytes.fromByteArray(input))
                .messageType(MessageType.RAW)
                .signingAlgorithm(SigningAlgorithmSpec.ML_DSA_SHAKE_256)
                .build(),
        ).signature().asByteArray()
    } catch (e: SdkException) {
        // Never echo the SDK message: it can name the key ARN.
        throw ReceiptSignerUnavailableException("signer_unavailable: ${e.javaClass.simpleName}", e)
    }

    override fun publicKeyDer(): ByteArray = spki.copyOf()

    /** Boot-time check: the configured key must be an enabled ML-DSA-87 sign/verify key. */
    fun validate() {
        val meta = kms.describeKey(DescribeKeyRequest.builder().keyId(keyId).build()).keyMetadata()
        require(meta.keySpec() == KeySpec.ML_DSA_87) { "receipt ML-DSA key must be ML_DSA_87" }
        require(meta.keyUsage() == KeyUsageType.SIGN_VERIFY) { "receipt ML-DSA key must be SIGN_VERIFY" }
        require(meta.enabled()) { "receipt ML-DSA key is disabled" }
        require(SigningAlgorithmSpec.ML_DSA_SHAKE_256 in meta.signingAlgorithms()) {
            "receipt ML-DSA key must support ML_DSA_SHAKE_256"
        }
    }
}

/** v2 selected with no managed key: every receipt stays PENDING as `signer_unconfigured`. */
object UnconfiguredMlDsaReceiptSigner : MlDsaReceiptSigner {
    override val kid: String get() = throw ReceiptSignerUnavailableException(UnconfiguredReceiptSigner.REASON)

    override fun sign(input: ByteArray): ByteArray =
        throw ReceiptSignerUnavailableException(UnconfiguredReceiptSigner.REASON)

    override fun publicKeyDer(): ByteArray = throw ReceiptSignerUnavailableException(UnconfiguredReceiptSigner.REASON)
}

/**
 * Which receipt version new receipts are signed as. [mlDsa] is non-null exactly for v2. Selected
 * by `openbank.delegation.receipt.format` (`v1` default, `v2` after the operator flips it).
 */
data class ReceiptFormat(val mlDsa: MlDsaReceiptSigner?) {
    val version: Int get() = if (mlDsa == null) 1 else 2

    companion object {
        val V1 = ReceiptFormat(null)
    }
}
