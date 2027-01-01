// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.metrics

import com.openbank.party.application.port.out.TaxIdBackfillOutcome
import com.openbank.party.application.port.out.TaxIdFailureReason
import com.openbank.party.application.port.out.TaxIdOperation
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The names and label values that `prometheus-rules-party-tax-id.yaml` matches. */
class MicrometerTaxIdMetricsAdapterTest {
    private val registry = SimpleMeterRegistry()
    private val instance = mockk<Instance<MeterRegistry>> {
        every { isResolvable } returns true
        every { get() } returns registry
    }
    private val adapter = MicrometerTaxIdMetricsAdapter(instance)

    @Test
    fun `failures are counted under the names the alerts read`() {
        adapter.sealFailed()
        adapter.requestFailed(TaxIdOperation.OPEN, TaxIdFailureReason.REJECTED)
        adapter.requestFailed(TaxIdOperation.SEAL, TaxIdFailureReason.UNAVAILABLE)
        adapter.backfillRow(TaxIdBackfillOutcome.MISMATCH)
        adapter.backfillRow(TaxIdBackfillOutcome.FAILED)

        assertThat(count("openbank.party.tax_id.seal.failed")).isEqualTo(1.0)
        assertThat(count(REQUEST_FAILED, "operation", "open", "reason", "rejected")).isEqualTo(1.0)
        assertThat(count(REQUEST_FAILED, "operation", "seal", "reason", "unavailable")).isEqualTo(1.0)
        assertThat(count(BACKFILL_ROWS, "outcome", "mismatch")).isEqualTo(1.0)
        assertThat(count(BACKFILL_ROWS, "outcome", "failed")).isEqualTo(1.0)
    }

    private fun count(name: String, vararg tags: String) = registry.get(name).tags(*tags).counter().count()

    private companion object {
        const val REQUEST_FAILED = "openbank.party.tax_id.request.failed"
        const val BACKFILL_ROWS = "openbank.party.tax_id.backfill.rows"
    }
}
