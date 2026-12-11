// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.signing

import com.openbank.audit.application.port.out.AnchorPq
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.quarkus.runtime.LaunchMode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.assertj.core.api.Assertions.assertThatIllegalStateException
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.DescribeKeyRequest
import software.amazon.awssdk.services.kms.model.DescribeKeyResponse
import software.amazon.awssdk.services.kms.model.KeyMetadata
import software.amazon.awssdk.services.kms.model.KeySpec
import software.amazon.awssdk.services.kms.model.KeyUsageType
import software.amazon.awssdk.services.kms.model.SignRequest
import software.amazon.awssdk.services.kms.model.SignResponse
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec
import java.util.Optional

/** ADR-0403 D5 boot validation for the audit-anchor ML-DSA-87 half (`AnchorSignerProducer.selectPq`). */
class AnchorPqSelectionTest {

    private val producer = AnchorSignerProducer()
    private val kms = mockk<KmsClient>()

    /** Aliases resolve to ARNs; two aliases of one key resolve to the same ARN. */
    private val arns = mapOf(
        "alias/legacy" to "arn:key/legacy",
        "alias/fresh" to "arn:key/fresh",
        "alias/fresh-again" to "arn:key/fresh",
        "alias/mldsa" to "arn:key/mldsa",
        "alias/mldsa-old" to "arn:key/mldsa-old",
    )

    private fun describe(
        spec: KeySpec = KeySpec.ML_DSA_87,
        usage: KeyUsageType = KeyUsageType.SIGN_VERIFY,
        enabled: Boolean = true,
        algorithms: List<SigningAlgorithmSpec> = listOf(SigningAlgorithmSpec.ML_DSA_SHAKE_256),
    ) {
        val request = slot<DescribeKeyRequest>()
        every { kms.describeKey(capture(request)) } answers {
            DescribeKeyResponse.builder().keyMetadata(
                KeyMetadata.builder()
                    .arn(arns.getValue(request.captured.keyId()))
                    .keySpec(spec)
                    .keyUsage(usage)
                    .enabled(enabled)
                    .signingAlgorithms(algorithms)
                    .build(),
            ).build()
        }
    }

    private fun dualConfig(
        kmsKey: String = "alias/fresh",
        mlDsa: String? = "alias/mldsa",
        legacy: String? = "alias/legacy",
        required: String? = "alias/fresh",
    ) = AnchorSignerProducer.PqConfig(
        format = "dual",
        signer = "kms",
        kmsKeyId = Optional.of(kmsKey),
        mlDsaKeyId = Optional.ofNullable(mlDsa),
        legacyKeyId = Optional.ofNullable(legacy),
        dualRequired = Optional.ofNullable(required),
        signingRequired = true,
    )

    private fun select(config: AnchorSignerProducer.PqConfig, mode: LaunchMode = LaunchMode.NORMAL) =
        producer.selectPq(config, mode) { kms }

    @Test
    fun `classical is the default and resolves no key at boot`() {
        val pq = select(AnchorSignerProducer.PqConfig("classical", "kms", Optional.of("alias/legacy")))

        assertThat(pq.signer).isNull()
        assertThat(pq.dualRequiredKeyIds).isEmpty()
        verify(exactly = 0) { kms.describeKey(any<DescribeKeyRequest>()) }
    }

    @Test
    fun `hmac classical is the plain legacy configuration`() {
        assertThat(select(AnchorSignerProducer.PqConfig("classical", "hmac"))).isEqualTo(AnchorPq.CLASSICAL)
    }

    @Test
    fun `dual under kms signs with the validated ML-DSA key and marks the fresh classical key`() {
        describe()
        val pq = select(dualConfig())

        assertThat(pq.signer).isInstanceOf(KmsMlDsaAnchorSigner::class.java)
        assertThat(pq.dualRequiredKeyIds).containsExactly("arn:key/fresh")
    }

    @Test
    fun `the ML-DSA signer sends RAW ML_DSA_SHAKE_256, never EXTERNAL_MU`() {
        val request = slot<SignRequest>()
        every { kms.sign(capture(request)) } returns SignResponse.builder()
            .signature(SdkBytes.fromByteArray(ByteArray(4627))).keyId("arn:key/mldsa").build()

        KmsMlDsaAnchorSigner(kms, "alias/mldsa").sign("d".repeat(64).toByteArray())

        assertThat(request.captured.messageTypeAsString()).isEqualTo("RAW")
        assertThat(request.captured.signingAlgorithmAsString()).isEqualTo("ML_DSA_SHAKE_256")
        assertThatIllegalArgumentException().isThrownBy {
            KmsMlDsaAnchorSigner(kms, "alias/mldsa").sign(ByteArray(4097))
        }
    }

    @Test
    fun `dual without an ML-DSA key fails boot`() {
        describe()
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig(mlDsa = null)) }
            .withMessageContaining("ml-dsa-kms-key-id is required")
    }

    @Test
    fun `the ML-DSA key must not resolve to the classical key`() {
        describe()
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig(mlDsa = "alias/fresh-again")) }
            .withMessageContaining("must not be the classical key")
    }

    @Test
    fun `dual must be signed under a FRESH classical key - compared by resolved ARN`() {
        describe()
        assertThatIllegalArgumentException()
            .isThrownBy { select(dualConfig(legacy = "alias/fresh-again", required = "alias/fresh")) }
            .withMessageContaining("FRESH")
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig(legacy = null)) }
            .withMessageContaining("legacy-kms-key-id is required")
    }

    @Test
    fun `dual requires the fresh classical key to be marked dual-required`() {
        describe()
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig(required = null)) }
            .withMessageContaining("dual-required-key-ids must list kms-key-id")
    }

    @Test
    fun `a dual-required key cannot be put back on classical-only signing`() {
        describe()
        val rollback = AnchorSignerProducer.PqConfig(
            "classical",
            "kms",
            kmsKeyId = Optional.of("alias/fresh"),
            dualRequired = Optional.of("alias/fresh-again"),
        )
        assertThatIllegalArgumentException().isThrownBy { select(rollback) }
            .withMessageContaining("dual-required")
    }

    @Test
    fun `the ML-DSA key must be ML_DSA_87, SIGN_VERIFY, enabled and support ML_DSA_SHAKE_256`() {
        describe(spec = KeySpec.ECC_NIST_P256)
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig()) }.withMessageContaining("ML_DSA_87")
        describe(usage = KeyUsageType.ENCRYPT_DECRYPT)
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig()) }.withMessageContaining("SIGN_VERIFY")
        describe(enabled = false)
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig()) }.withMessageContaining("disabled")
        describe(algorithms = emptyList())
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig()) }
            .withMessageContaining("ML_DSA_SHAKE_256")
    }

    @Test
    fun `trust is pinned to configured ARNs plus the active ML-DSA key`() {
        describe()
        val pq = select(dualConfig().copy(trusted = Optional.of("alias/mldsa-old")))
        every { kms.getPublicKey(any<software.amazon.awssdk.services.kms.model.GetPublicKeyRequest>()) } returns
            software.amazon.awssdk.services.kms.model.GetPublicKeyResponse.builder()
                .publicKey(SdkBytes.fromByteArray(byteArrayOf(1))).build()

        assertThat(pq.trust.publicKeyDer("arn:key/mldsa")).isNotNull()
        assertThat(pq.trust.publicKeyDer("arn:key/mldsa-old")).isNotNull()
        assertThat(pq.trust.publicKeyDer("arn:key/attacker")).isNull()
    }

    @Test
    fun `dual under hmac is a dev and test convenience only`() {
        assertThat(
            select(AnchorSignerProducer.PqConfig("dual", "hmac", signingRequired = true), LaunchMode.TEST).signer,
        )
            .isInstanceOf(LocalMlDsaAnchorSigner::class.java)
        assertThatIllegalStateException()
            .isThrownBy {
                select(AnchorSignerProducer.PqConfig("dual", "hmac", signingRequired = true), LaunchMode.NORMAL)
            }
    }

    @Test
    fun `an unknown format aborts boot`() {
        assertThatIllegalStateException().isThrownBy { select(AnchorSignerProducer.PqConfig("v3", "hmac")) }
    }

    @Test
    fun `dual with optional signing is refused - a failed ML-DSA half would store an unsigned anchor`() {
        describe()
        assertThatIllegalArgumentException().isThrownBy { select(dualConfig().copy(signingRequired = false)) }
            .withMessageContaining("signing-required=true")
        assertThatIllegalArgumentException()
            .isThrownBy { select(AnchorSignerProducer.PqConfig("dual", "hmac"), LaunchMode.TEST) }
            .withMessageContaining("signing-required=true")
    }

    @Test
    fun `classical with a dual-required marker but no trusted ML-DSA key is refused`() {
        describe()
        val noTrust = AnchorSignerProducer.PqConfig(
            "classical",
            "kms",
            kmsKeyId = Optional.of("alias/legacy"),
            dualRequired = Optional.of("alias/fresh"),
        )
        assertThatIllegalArgumentException().isThrownBy { select(noTrust) }
            .withMessageContaining("ml-dsa-trusted-key-ids")
        assertThat(select(noTrust.copy(trusted = Optional.of("alias/mldsa"))).trust.trustsAnyKey).isTrue()
    }
}
