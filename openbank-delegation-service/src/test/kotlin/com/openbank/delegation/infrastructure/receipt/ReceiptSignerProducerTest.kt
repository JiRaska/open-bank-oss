// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional

class ReceiptSignerProducerTest {
    private val producer = ReceiptSignerProducer()

    @Test
    fun `none signs nothing - receipts stay PENDING under a named reason instead of a throwaway key`() {
        val signer = producer.select("none", Optional.empty(), Optional.empty()) { mockk() }
        assertThatThrownBy { signer.signDer(byteArrayOf(1)) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java)
            .hasMessageContaining("signer_unconfigured")
    }

    @Test
    fun `kms without its key id or kid refuses to boot`() {
        assertThatThrownBy { producer.select("kms", Optional.empty(), Optional.of("k1")) { mockk() } }
            .hasMessageContaining("kms-key-id")
        assertThatThrownBy { producer.select("kms", Optional.of("key"), Optional.empty()) { mockk() } }
            .hasMessageContaining("kid")
        assertThat(producer.select("kms", Optional.of("key"), Optional.of("k1")) { mockk() }.kid).isEqualTo("k1")
    }

    @Test
    fun `an unknown signer name fails loudly`() {
        assertThatThrownBy { producer.select("hmac", Optional.empty(), Optional.empty()) { mockk() } }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
