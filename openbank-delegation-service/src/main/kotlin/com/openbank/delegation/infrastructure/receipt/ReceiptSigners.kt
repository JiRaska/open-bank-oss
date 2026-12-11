// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import io.quarkus.runtime.LaunchMode
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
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
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.HexFormat
import java.util.Optional

/**
 * Development and test signer: a software P-256 key generated at boot and never persisted. Its
 * receipts verify against the public key it reports, and against nothing after a restart — which
 * is exactly the evidential weight a dev key should have. Never selected outside dev/test.
 */
class LocalReceiptSigner(private val keyPair: KeyPair = generate()) : ReceiptSigner {
    override val kid: String = kidOf("local", keyPair.public.encoded)

    override fun signDer(input: ByteArray): ByteArray = Signature.getInstance(ALG).run {
        initSign(keyPair.private)
        update(input)
        sign()
    }

    override fun publicKeyDer(): ByteArray = keyPair.public.encoded

    companion object {
        private const val ALG = "SHA256withECDSA"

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
class KmsReceiptSigner(private val kms: KmsClient, private val keyId: String) : ReceiptSigner {
    // A KMS failure here (throttling, network, a revoked grant) is the signer being unavailable,
    // exactly like a failed Sign call: the row stays PENDING as `signer_unavailable`, not `other`.
    // `lazy` retries on the next access after a throw, so a transient failure heals by itself.
    private val spki: ByteArray by lazy {
        try {
            kms.getPublicKey(GetPublicKeyRequest.builder().keyId(keyId).build()).publicKey().asByteArray()
        } catch (e: SdkException) {
            throw ReceiptSignerUnavailableException("signer_unavailable: ${e.javaClass.simpleName}", e)
        }
    }

    /** Derived from the key itself, so a kid can never be pointed at another key by configuration. */
    override val kid: String get() = kidOf("kms", spki)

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

    override fun publicKeyDer(): ByteArray = spki.copyOf()

    /** Boot-time check: the configured key must be an enabled P-256 sign/verify key. */
    fun validate() {
        val meta = kms.describeKey(DescribeKeyRequest.builder().keyId(keyId).build()).keyMetadata()
        require(meta.keySpec() == KeySpec.ECC_NIST_P256) { "receipt key must be ECC_NIST_P256" }
        require(meta.keyUsage() == KeyUsageType.SIGN_VERIFY) { "receipt key must be SIGN_VERIFY" }
        require(meta.enabled()) { "receipt key is disabled" }
    }
}

/** `<prefix>-` + the first 16 hex digits of SHA-256 over the SubjectPublicKeyInfo. */
internal fun kidOf(prefix: String, spki: ByteArray): String =
    prefix + "-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki)).take(KID_HEX)

private const val KID_HEX = 16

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
    private companion object {
        private val log = org.jboss.logging.Logger.getLogger(ReceiptSignerProducer::class.java)

        fun arnOf(kms: KmsClient, keyId: String): String {
            require(keyId.isNotEmpty()) { "openbank.delegation.receipt.kms-key-id is required when signer=kms" }
            return kms.describeKey(DescribeKeyRequest.builder().keyId(keyId).build()).keyMetadata().arn()
        }

        /** Well under the per-row work in one lease (ReceiptSigningJob.LEASE / BATCH). */
        val KMS_CALL_TIMEOUT: Duration = Duration.ofSeconds(3)
    }

    @Produces
    @Singleton
    fun signer(
        @ConfigProperty(name = "openbank.delegation.receipt.signer", defaultValue = "local") signer: String,
        // Optional<String>: application.yaml binds ${…:} placeholders, which SmallRye reads as no value.
        @ConfigProperty(name = "openbank.delegation.receipt.kms-key-id") keyId: Optional<String>,
    ): ReceiptSigner = select(signer, keyId, LaunchMode.current()) {
        KmsClient.builder().overrideConfiguration { it.apiCallTimeout(KMS_CALL_TIMEOUT) }.build()
    }

    /**
     * ADR-0403 D3 step 2: `openbank.delegation.receipt.format` = `v1` (default) or `v2`. v2 needs an
     * ML-DSA-87 key of its own: a dev/test software key under signer=local, the managed key named by
     * `openbank.delegation.receipt.ml-dsa-kms-key-id` under signer=kms (validated at boot), and none
     * under signer=none, where receipts already wait as signer_unconfigured.
     */
    @Produces
    @Singleton
    @io.quarkus.runtime.Startup
    fun format(
        @ConfigProperty(name = "openbank.delegation.receipt.format", defaultValue = "v1") format: String,
        @ConfigProperty(name = "openbank.delegation.receipt.signer", defaultValue = "local") signer: String,
        @ConfigProperty(name = "openbank.delegation.receipt.kms-key-id") keyId: Optional<String>,
        @ConfigProperty(name = "openbank.delegation.receipt.ml-dsa-kms-key-id") mlDsaKeyId: Optional<String>,
        // The key that signed v1 receipts: v2 must never be signed under it (ADR-0403 D3 step 2).
        @ConfigProperty(name = "openbank.delegation.receipt.v1-kms-key-id") v1KeyId: Optional<String>,
    ): ReceiptFormat = selectFormat(format, signer, keyId, mlDsaKeyId, LaunchMode.current(), v1KeyId) {
        KmsClient.builder().overrideConfiguration { it.apiCallTimeout(KMS_CALL_TIMEOUT) }.build()
    }

    @Suppress("LongParameterList")
    internal fun selectFormat(
        format: String,
        signer: String,
        keyId: Optional<String>,
        mlDsaKeyId: Optional<String>,
        launchMode: LaunchMode,
        v1KeyId: Optional<String> = Optional.empty(),
        client: () -> KmsClient,
    ): ReceiptFormat = when (format.trim().lowercase()) {
        "v1" -> ReceiptFormat.V1
        "v2" -> ReceiptFormat(
            when (signer.trim().lowercase()) {
                "local" -> {
                    check(launchMode != LaunchMode.NORMAL) {
                        "openbank.delegation.receipt.signer=local is dev/test only"
                    }
                    LocalMlDsaReceiptSigner()
                }
                "none" -> UnconfiguredMlDsaReceiptSigner
                "kms" -> {
                    val key = mlDsaKeyId.orElse("").trim()
                    require(key.isNotEmpty()) {
                        "openbank.delegation.receipt.ml-dsa-kms-key-id is required when format=v2 and signer=kms"
                    }
                    val kms = client()
                    // Compare the RESOLVED keys, never the configured strings: an alias, a key id and
                    // an ARN can all name one key.
                    val esArn = arnOf(kms, keyId.orElse("").trim())
                    require(arnOf(kms, key) != esArn) { "the ML-DSA key must not be the ES256 key" }
                    val v1 = v1KeyId.orElse("").trim()
                    if (v1.isEmpty()) {
                        log.warn(
                            "openbank.delegation.receipt.v1-kms-key-id is not set: nothing stops receipt v2 " +
                                "from being signed under the key that signed v1 (ADR-0403 D3 step 2)",
                        )
                    } else {
                        require(arnOf(kms, v1) != esArn) {
                            "receipt v2 must be signed under a FRESH ES256 key, not the v1 key"
                        }
                    }
                    KmsMlDsaReceiptSigner(kms, key).also { it.validate() }
                }
                else -> error("Unsupported openbank.delegation.receipt.signer '$signer' (use local, none or kms)")
            },
        )
        else -> error("Unsupported openbank.delegation.receipt.format '$format' (use v1 or v2)")
    }

    internal fun select(
        signer: String,
        keyId: Optional<String>,
        launchMode: LaunchMode,
        client: () -> KmsClient,
    ): ReceiptSigner = when (signer.trim().lowercase()) {
        "local" -> {
            // A throwaway key in production would mint receipts nobody can verify: refuse to boot.
            check(launchMode != LaunchMode.NORMAL) { "openbank.delegation.receipt.signer=local is dev/test only" }
            LocalReceiptSigner()
        }
        "none" -> UnconfiguredReceiptSigner
        "kms" -> {
            val key = keyId.orElse("").trim()
            require(key.isNotEmpty()) { "openbank.delegation.receipt.kms-key-id is required when signer=kms" }
            KmsReceiptSigner(client(), key).also { it.validate() }
        }
        else -> error("Unsupported openbank.delegation.receipt.signer '$signer' (use local, none or kms)")
    }
}
