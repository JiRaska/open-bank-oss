// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.observability

import com.openbank.sepa.application.port.out.NoticeFailure
import com.openbank.sepa.application.port.out.RejectedNoticeMetricsPort
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/**
 * `openbank_payment_rejected_notice_failures_total{rail, step}`: one per failed attempt to tell a customer
 * about a rejected payment. No payment, account or customer is a label. Registered at startup, so "none"
 * reads as 0.
 */
@Startup
@ApplicationScoped
class RejectedNoticeMetrics : RejectedNoticeMetricsPort {
    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var counters: Map<NoticeFailure, Counter> = emptyMap()

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        counters = NoticeFailure.entries.associateWith { step ->
            registry.counter(METRIC, "rail", "SEPA", "step", step.name.lowercase())
        }
    }

    override fun failed(at: NoticeFailure) {
        counters[at]?.increment()
    }

    companion object {
        const val METRIC = "openbank.payment.rejected.notice.failures"
    }
}
