// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest
import software.amazon.awssdk.services.kms.model.MessageType
import software.amazon.awssdk.services.kms.model.SignRequest
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.HexFormat
import java.util.Optional

/**
 * Development and test signer: a software P-256 key generated at boot and never persisted. Its
 * receipts verify against the public key it reports, and against nothing after a restart — which
 * is exactly the evidential weight a dev key should have. Never selected outside dev/test.
 */
class LocalReceiptSigner(private val keyPair: KeyPair = generate()) : ReceiptSigner {
    override val kid: String = "local-" + HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(keyPair.public.encoded),
    ).take(KID_HEX)

    override fun signDer(input: ByteArray): ByteArray = Signature.getInstance(ALG).run {
        initSign(keyPair.private)
        update(input)
        sign()
    }

    override fun publicKeyDer(): ByteArray = keyPair.public.encoded

    companion object {
        private const val ALG = "SHA256withECDSA"
        private const val KID_HEX = 16

        fun generate(): KeyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
    }
}

/**
 * The managed-key signer (ADR-0401 D2): the private key never leaves the HSM; the message is sent
 * RAW and hashed there with ECDSA_SHA_256. [kid] is the configured key identifier, which the
 * published key set maps to this key's public half.
 */
class KmsReceiptSigner(private val kms: KmsClient, private val keyId: String, override val kid: String) :
    ReceiptSigner {
    override fun signDer(input: ByteArray): ByteArray = try {
        kms.sign(
            SignRequest.builder()
                .keyId(keyId)
                .message(SdkBytes.fromByteArray(input))
                .messageType(MessageType.RAW)
                .signingAlgorithm(SigningAlgorithmSpec.ECDSA_SHA_256)
                .build(),
        ).signature().asByteArray()
    } catch (e: SdkException) {
        // Never echo the SDK message: it can name the key ARN. The class is enough to triage.
        throw ReceiptSignerUnavailableException("signer_unavailable: ${e.javaClass.simpleName}", e)
    }

    override fun publicKeyDer(): ByteArray =
        kms.getPublicKey(GetPublicKeyRequest.builder().keyId(keyId).build()).publicKey().asByteArray()
}

/**
 * The signer of a deployment with no managed key configured yet. It signs nothing: every receipt
 * stays PENDING under reason `signer_unconfigured`, visible and alerted, rather than being signed
 * by a throwaway key nobody can ever verify against. Fail closed on evidence, never on approval.
 */
object UnconfiguredReceiptSigner : ReceiptSigner {
    override val kid: String get() = throw ReceiptSignerUnavailableException(REASON)

    override fun signDer(input: ByteArray): ByteArray = throw ReceiptSignerUnavailableException(REASON)

    override fun publicKeyDer(): ByteArray = throw ReceiptSignerUnavailableException(REASON)

    const val REASON = "signer_unconfigured: no managed receipt key configured"
}

/** Selects the dev/test software signer or the managed-key signer. Fails at boot on a half config. */
@Singleton
class ReceiptSignerProducer {
    @Produces
    @Singleton
    fun signer(
        @ConfigProperty(name = "openbank.delegation.receipt.signer", defaultValue = "local") signer: String,
        // Optional<String>: application.yaml binds ${…:} placeholders, which SmallRye reads as no value.
        @ConfigProperty(name = "openbank.delegation.receipt.kms-key-id") keyId: Optional<String>,
        @ConfigProperty(name = "openbank.delegation.receipt.kid") kid: Optional<String>,
    ): ReceiptSigner = select(signer, keyId, kid) { KmsClient.builder().build() }

    internal fun select(
        signer: String,
        keyId: Optional<String>,
        kid: Optional<String>,
        client: () -> KmsClient,
    ): ReceiptSigner = when (signer.trim().lowercase()) {
        "local" -> LocalReceiptSigner()
        "none" -> UnconfiguredReceiptSigner
        "kms" -> {
            val key = keyId.orElse("").trim()
            val id = kid.orElse("").trim()
            require(key.isNotEmpty()) { "openbank.delegation.receipt.kms-key-id is required when signer=kms" }
            require(id.isNotEmpty()) { "openbank.delegation.receipt.kid is required when signer=kms" }
            KmsReceiptSigner(client(), key, id)
        }
        else -> error("Unsupported openbank.delegation.receipt.signer '$signer' (use local, none or kms)")
    }
}
