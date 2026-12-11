// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.LaunchMode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.DescribeKeyRequest
import software.amazon.awssdk.services.kms.model.DescribeKeyResponse
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse
import software.amazon.awssdk.services.kms.model.KeyMetadata
import software.amazon.awssdk.services.kms.model.KeySpec
import software.amazon.awssdk.services.kms.model.KeyUsageType
import java.util.Optional

class ReceiptSignerProducerTest {
    private val producer = ReceiptSignerProducer()

    @Test
    fun `none signs nothing - receipts stay PENDING under a named reason instead of a throwaway key`() {
        val signer = producer.select("none", Optional.empty(), LaunchMode.NORMAL) { mockk() }
        assertThatThrownBy { signer.signDer(byteArrayOf(1)) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java)
            .hasMessageContaining("signer_unconfigured")
    }

    @Test
    fun `the local throwaway signer refuses to boot in production and runs in dev and test`() {
        assertThatThrownBy { producer.select("local", Optional.empty(), LaunchMode.NORMAL) { mockk() } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("dev/test only")
        listOf(LaunchMode.TEST, LaunchMode.DEVELOPMENT).forEach { mode ->
            assertThat(producer.select("local", Optional.empty(), mode) { mockk() }.kid).startsWith("local-")
        }
    }

    private fun kms(spec: KeySpec, usage: KeyUsageType, enabled: Boolean = true): KmsClient = mockk {
        every { describeKey(any<DescribeKeyRequest>()) } returns DescribeKeyResponse.builder()
            .keyMetadata(KeyMetadata.builder().keySpec(spec).keyUsage(usage).enabled(enabled).build()).build()
        every { getPublicKey(any<GetPublicKeyRequest>()) } returns GetPublicKeyResponse.builder()
            .publicKey(SdkBytes.fromByteArray(LocalReceiptSigner().publicKeyDer())).build()
    }

    @Test
    fun `kms needs its key id, validates the key spec at boot and derives the kid from the key`() {
        assertThatThrownBy { producer.select("kms", Optional.empty(), LaunchMode.NORMAL) { mockk() } }
            .hasMessageContaining("kms-key-id")
        val ok = producer.select("kms", Optional.of("alias/k"), LaunchMode.NORMAL) {
            kms(KeySpec.ECC_NIST_P256, KeyUsageType.SIGN_VERIFY)
        }
        assertThat(ok.kid).matches("kms-[0-9a-f]{16}")
        assertThatThrownBy {
            producer.select("kms", Optional.of("alias/k"), LaunchMode.NORMAL) {
                kms(KeySpec.RSA_2048, KeyUsageType.SIGN_VERIFY)
            }
        }.hasMessageContaining("ECC_NIST_P256")
        assertThatThrownBy {
            producer.select("kms", Optional.of("alias/k"), LaunchMode.NORMAL) {
                kms(KeySpec.ECC_NIST_P256, KeyUsageType.SIGN_VERIFY, enabled = false)
            }
        }.hasMessageContaining("disabled")
    }

    @Test
    fun `an unknown signer name fails loudly`() {
        assertThatThrownBy { producer.select("hmac", Optional.empty(), LaunchMode.NORMAL) { mockk() } }
            .isInstanceOf(IllegalStateException::class.java)
    }
}

class ReceiptFormatSelectionTest {
    private val producer = ReceiptSignerProducer()
    private val none = Optional.empty<String>()

    private fun kms(spec: KeySpec, enabled: Boolean = true): KmsClient = mockk {
        every { describeKey(any<DescribeKeyRequest>()) } returns DescribeKeyResponse.builder()
            .keyMetadata(
                KeyMetadata.builder().keySpec(spec).keyUsage(KeyUsageType.SIGN_VERIFY).enabled(enabled).build(),
            )
            .build()
        every { getPublicKey(any<GetPublicKeyRequest>()) } returns GetPublicKeyResponse.builder()
            .publicKey(SdkBytes.fromByteArray(LocalMlDsaReceiptSigner().publicKeyDer())).build()
    }

    @Test
    fun `v1 is the default and needs no ML-DSA key at all`() {
        assertThat(producer.selectFormat("v1", "kms", Optional.of("alias/es"), none, LaunchMode.NORMAL) { mockk() })
            .isEqualTo(ReceiptFormat.V1)
        assertThat(ReceiptFormat.V1.version).isEqualTo(1)
    }

    @Test
    fun `v2 under local uses a dev-only software ML-DSA key and refuses production`() {
        val format = producer.selectFormat("v2", "local", none, none, LaunchMode.TEST) { mockk() }
        assertThat(format.version).isEqualTo(2)
        assertThat(format.mlDsa!!.kid).startsWith("local-mldsa-")
        assertThatThrownBy { producer.selectFormat("v2", "local", none, none, LaunchMode.NORMAL) { mockk() } }
            .hasMessageContaining("dev/test only")
    }

    @Test
    fun `v2 under none waits as signer_unconfigured`() {
        val format = producer.selectFormat("v2", "none", none, none, LaunchMode.NORMAL) { mockk() }
        assertThatThrownBy { format.mlDsa!!.sign(byteArrayOf(1)) }.hasMessageContaining("signer_unconfigured")
    }

    @Test
    fun `v2 under kms needs its own ML_DSA_87 key, validated at boot`() {
        val es = Optional.of("alias/es")
        assertThatThrownBy { producer.selectFormat("v2", "kms", es, none, LaunchMode.NORMAL) { mockk() } }
            .hasMessageContaining("ml-dsa-kms-key-id")
        assertThatThrownBy { producer.selectFormat("v2", "kms", es, es, LaunchMode.NORMAL) { mockk() } }
            .hasMessageContaining("must not be the ES256 key")
        assertThatThrownBy {
            producer.selectFormat("v2", "kms", es, Optional.of("alias/ml"), LaunchMode.NORMAL) {
                kms(KeySpec.ECC_NIST_P256)
            }
        }.hasMessageContaining("ML_DSA_87")
        assertThatThrownBy {
            producer.selectFormat("v2", "kms", es, Optional.of("alias/ml"), LaunchMode.NORMAL) {
                kms(KeySpec.ML_DSA_87, enabled = false)
            }
        }.hasMessageContaining("disabled")
        val ok = producer.selectFormat("v2", "kms", es, Optional.of("alias/ml"), LaunchMode.NORMAL) {
            kms(KeySpec.ML_DSA_87)
        }
        assertThat(ok.mlDsa!!.kid).matches("kms-mldsa-[0-9a-f]{16}")
    }

    @Test
    fun `the managed ML-DSA signer sends RAW ML_DSA_SHAKE_256, never EXTERNAL_MU`() {
        val requests = mutableListOf<software.amazon.awssdk.services.kms.model.SignRequest>()
        val client: KmsClient = mockk {
            every { sign(capture(requests)) } returns software.amazon.awssdk.services.kms.model.SignResponse.builder()
                .signature(SdkBytes.fromByteArray(ByteArray(4627))).build()
        }
        KmsMlDsaReceiptSigner(client, "alias/ml").sign(byteArrayOf(1, 2, 3))
        assertThat(requests.single().messageType())
            .isEqualTo(software.amazon.awssdk.services.kms.model.MessageType.RAW)
        assertThat(requests.single().signingAlgorithm())
            .isEqualTo(software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec.ML_DSA_SHAKE_256)
    }

    @Test
    fun `an unknown format fails loudly`() {
        assertThatThrownBy { producer.selectFormat("v3", "local", none, none, LaunchMode.TEST) { mockk() } }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
