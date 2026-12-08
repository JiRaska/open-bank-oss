// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.smallrye.mutiny.Multi
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Duration

private const val PROBE_INTERVAL_SECONDS = 30L

/** Samples over the admission client's connection independently of customer traffic and pod readiness. */
@Startup
@ApplicationScoped
internal class CustomerReplayStoreHealth(store: ValkeyDpopReplayStore?, registry: MeterRegistry, ticks: Multi<Long>) {
    @Inject
    constructor(channel: CustomerChannel, registry: MeterRegistry) : this(
        channel.valkeyReplayStore,
        registry,
        Multi.createFrom().ticks().every(Duration.ofSeconds(PROBE_INTERVAL_SECONDS)),
    )

    @Volatile
    private var lastResult = Double.NaN

    @Volatile
    private var clockOffset = Double.NaN

    @Volatile
    private var highWaterLead = Double.NaN

    private val subscriptions = store?.let { activeStore ->
        Gauge.builder("openbank.mcp.customer.replay.store.up") { lastResult }
            .description("Whether the customer replay store accepted the latest bounded write probe")
            .register(registry)
        // The replay epoch fence assumes pod and store clocks agree within the margin. Measured here, per
        // pod against the store's own clock: chrony's max-error bounds a node against UTC, not two nodes
        // against each other.
        Gauge.builder("openbank.mcp.customer.replay.clock.offset.seconds") { clockOffset }
            .description("This pod's clock minus the replay store's clock (round-trip midpoint)")
            .register(registry)
        Gauge.builder("openbank.mcp.customer.replay.high.water.lead.seconds") { highWaterLead }
            .description("Replay high-water mark minus the store's clock; bounded by the epoch margin")
            .register(registry)
        listOf(
            ticks.onOverflow().drop().onItem().transformToUniAndConcatenate { activeStore.canWrite() }
                .subscribe().with { up -> lastResult = if (up) 1.0 else 0.0 },
            ticks.onOverflow().drop().onItem().transformToUniAndConcatenate { activeStore.clockSample() }
                .subscribe().with { sample ->
                    clockOffset = sample?.first ?: Double.NaN
                    highWaterLead = sample?.second ?: Double.NaN
                },
        )
    }

    @PreDestroy
    fun stop() {
        subscriptions?.forEach { it.cancel() }
    }
}
