// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.observability

import com.openbank.transaction.application.port.out.RecordOnlyMetricsPort
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * `openbank_record_only_failures_total{producer,reason}` (ADR-0392 3a).
 *
 * Every producer x reason series is registered at 0 at BOOT (@Startup): `increase()` cannot see a
 * counter whose first sample is already 1, so a series born on the first failure would never
 * fire RecordOnlyTransactionTerminalFailure. Both label sets are closed enums: 3 producers x 10 reasons = 30 series, fixed.
 */
@Startup
@ApplicationScoped
class MicrometerRecordOnlyMetrics(registry: MeterRegistry) : RecordOnlyMetricsPort {

    private val counters: Map<Pair<RecordOnlyProducer, RecordOnlyFailureReason>, Counter> =
        RecordOnlyProducer.entries.flatMap { producer ->
            RecordOnlyFailureReason.entries.map { reason ->
                (producer to reason) to Counter.builder(METRIC)
                    .description("ADR-0392 record-only transactions refused, by producer and reason")
                    .tag("producer", producer.label)
                    .tag("reason", reason.label)
                    .register(registry)
            }
        }.toMap()

    override fun failure(producer: RecordOnlyProducer, reason: RecordOnlyFailureReason) {
        counters.getValue(producer to reason).increment()
    }

    companion object {
        const val METRIC = "openbank.record.only.failures"
    }
}
