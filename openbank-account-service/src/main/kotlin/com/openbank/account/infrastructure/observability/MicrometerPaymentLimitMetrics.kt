// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.observability

import com.openbank.account.application.port.out.PaymentLimitMetrics
import com.openbank.account.application.port.out.PaymentLimitResult
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/** `openbank.account.payment.limit.results{result}`, every series present from startup. */
@Startup
@ApplicationScoped
class MicrometerPaymentLimitMetrics(registry: MeterRegistry) : PaymentLimitMetrics {
    private val counters: Map<PaymentLimitResult, Counter> = PaymentLimitResult.entries.associateWith { result ->
        Counter.builder(RESULTS_METRIC)
            .description("Payment limit reservations and settlements by result")
            .tag("service", "account")
            .tag("result", result.name.lowercase())
            .register(registry)
    }

    override fun record(result: PaymentLimitResult) {
        counters.getValue(result).increment()
    }

    companion object {
        const val RESULTS_METRIC = "openbank.account.payment.limit.results"
    }
}
