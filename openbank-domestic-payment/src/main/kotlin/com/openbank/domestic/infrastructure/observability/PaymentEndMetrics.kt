// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.observability

import com.openbank.domestic.application.port.out.PaymentEndMetricsPort
import com.openbank.domestic.application.workflow.FailedStep
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/** Registered at startup, so "none" reads as 0 and not as an absent series. */
@Startup
@ApplicationScoped
class PaymentEndMetrics : PaymentEndMetricsPort {

    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var abandoned: Map<String, Counter> = emptyMap()
    private var checkFailed: Counter? = null
    private var noticeGivenUp: Counter? = null

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        abandoned = FailedStep.LABELS.associateWith { step ->
            Counter.builder(ABANDONED_METRIC)
                .tag(RAIL_TAG, RAIL)
                .tag(STEP_TAG, step)
                .description("Payments rejected unsent because their workflow run had failed, by where it failed")
                .register(registry)
        }
        checkFailed = Counter.builder(CHECK_FAILED_METRIC)
            .tag(RAIL_TAG, RAIL)
            .description("Checks of an unsent payment that could not establish or write its state")
            .register(registry)
        noticeGivenUp = Counter.builder(NOTICE_GIVEN_UP_METRIC)
            .tag(RAIL_TAG, RAIL)
            .description("Rejected payments whose account owner was never told")
            .register(registry)
    }

    override fun recordAbandonedRejected(step: FailedStep) {
        abandoned[step.label]?.increment()
    }

    override fun recordAbandonedCheckFailed() {
        checkFailed?.increment()
    }

    override fun recordNoticeGivenUp() {
        noticeGivenUp?.increment()
    }

    companion object {
        const val ABANDONED_METRIC = "openbank.payment.submission.abandoned"
        const val CHECK_FAILED_METRIC = "openbank.payment.submission.abandoned.check.failed"
        const val NOTICE_GIVEN_UP_METRIC = "openbank.payment.failed.notice.given.up"
        const val STEP_TAG = "step"
        private const val RAIL_TAG = "rail"
        private const val RAIL = "DOMESTIC"
    }
}
