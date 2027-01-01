// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.metrics

import com.openbank.party.application.port.out.TaxIdBackfillOutcome
import com.openbank.party.application.port.out.TaxIdBackfillProgress
import com.openbank.party.application.port.out.TaxIdFailureReason
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdOperation
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import java.util.concurrent.atomic.AtomicLong

/**
 * `openbank.party.tax_id.*`. The two row gauges register on the first completed run, never at 0 on a
 * cold pod: "no unverified rows" is what permits removing the plaintext, so it must be measured.
 */
@ApplicationScoped
class MicrometerTaxIdMetricsAdapter(private val registryInstance: Instance<MeterRegistry>) : TaxIdMetricsPort {
    private val plaintextRows = AtomicLong()
    private val unverifiedRows = AtomicLong()

    override fun sealFailed() {
        registry()?.counter("openbank.party.tax_id.seal.failed")?.increment()
    }

    override fun requestFailed(operation: TaxIdOperation, reason: TaxIdFailureReason) {
        registry()?.counter(
            "openbank.party.tax_id.request.failed",
            "operation",
            operation.name.lowercase(),
            "reason",
            reason.name.lowercase(),
        )?.increment()
    }

    override fun backfillRow(outcome: TaxIdBackfillOutcome) {
        registry()?.counter("openbank.party.tax_id.backfill.rows", "outcome", outcome.name.lowercase())?.increment()
    }

    override fun backfillProgress(progress: TaxIdBackfillProgress) {
        plaintextRows.set(progress.plaintext)
        unverifiedRows.set(progress.unverified)
        registry()?.let {
            Gauge.builder("openbank.party.tax_id.plaintext.rows", plaintextRows) { v -> v.toDouble() }.register(it)
            Gauge.builder("openbank.party.tax_id.unverified.rows", unverifiedRows) { v -> v.toDouble() }.register(it)
        }
    }

    private fun registry(): MeterRegistry? = if (registryInstance.isResolvable) registryInstance.get() else null
}
