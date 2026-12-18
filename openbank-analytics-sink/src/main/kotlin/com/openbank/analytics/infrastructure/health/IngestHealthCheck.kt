// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.health

import com.openbank.analytics.application.IngestFreshness
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.health.HealthCheck
import org.eclipse.microprofile.health.HealthCheckResponse
import org.eclipse.microprofile.health.Readiness

/**
 * Readiness probe for the analytics sink (ADR-0023, F8).
 *
 * Always UP once the application is running: readiness answers "can this pod serve and ingest", and
 * nothing this check could read answers that.
 *  - Event age (`now - occurredAt` of the last event) is not a backlog. It is the age of one event and
 *    only moves when another arrives, so a replayed or late event took the only replica out of
 *    readiness on a sink that was fully caught up (`0/1` until restart, #19268), while a sink that
 *    had stopped consuming kept its last small value and stayed Ready.
 *  - The quarantine count is a process-lifetime counter that never decreases, so crossing a threshold
 *    could only be cleared by a restart. Taking the sole replica out of service for stored,
 *    already-parked messages does not help them and hides the REST endpoints.
 *
 * The values are still reported as data so an operator reading `/q/health/ready` sees them. A stalled
 * or lagging sink is an alert on the consumer-group lag (`AnalyticsSinkConsumerBacklog`), not a probe.
 */
@Readiness
@ApplicationScoped
class IngestHealthCheck : HealthCheck {

    @Inject lateinit var freshness: IngestFreshness

    override fun call(): HealthCheckResponse =
        HealthCheckResponse.named("analytics-ingest-freshness")
            .withData("lastEventAgeSeconds", freshness.currentLagSeconds())
            .withData("deadLetters", freshness.deadLetters())
            .withData("lastIngestEpochMs", freshness.lastIngestEpochMs())
            .up()
            .build()
}
