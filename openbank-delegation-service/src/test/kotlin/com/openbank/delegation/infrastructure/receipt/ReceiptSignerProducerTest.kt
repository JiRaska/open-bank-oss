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
