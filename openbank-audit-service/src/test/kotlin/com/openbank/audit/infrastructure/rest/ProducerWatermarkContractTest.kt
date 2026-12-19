// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.infrastructure.rest

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ProducerWatermarkContractTest {
    @Test
    fun `independent watermark is an additive documented API`() {
        val contract = checkNotNull(javaClass.getResource("/openapi.yaml")).readText()
        assertThat(contract).contains("version: 1.11.0")
        assertThat(contract).contains("/api/v1/audit/producer-watermarks/{producer}:")
        assertThat(contract).contains("operationId: producerWatermark")
        assertThat(contract).contains("AdminElevationWatermark:")
        assertThat(contract).contains("required: [seq, hash]")
        assertThat(contract).contains("enum: [legal-process-service]")
    }
}
