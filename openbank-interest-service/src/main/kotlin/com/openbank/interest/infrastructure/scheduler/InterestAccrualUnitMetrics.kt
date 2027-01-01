// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * Registers the unavailable-balance unit counter of the daily accrual at boot.
 *
 * The workflow recorder creates it on the first failed unit, so the series would first appear
 * already above zero and Prometheus `increase()` would not see that failure.
 */
@Startup
@ApplicationScoped
internal class InterestAccrualUnitMetrics(registry: MeterRegistry) {
    val balanceUnavailable: Counter = Counter.builder(WorkflowLivenessMetrics.UNITS)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "interest-accrual")
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "failed")
        .tag(WorkflowLivenessMetrics.REASON_TAG, "balance_unavailable")
        .register(registry)
}
