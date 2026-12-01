// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.lifecycle

import io.quarkus.arc.Arc
import io.quarkus.scheduler.Scheduler
import io.smallrye.reactive.messaging.ChannelRegistry
import io.smallrye.reactive.messaging.kafka.KafkaClientService
import java.time.Duration

/**
 * Something that can stop admitting NEW work at shutdown. [pause] returns a short human summary
 * for the shutdown log line; it must not throw for an absent subsystem (return a summary instead).
 */
fun interface QuiesceTarget {
    fun pause(): String
}

/** True when [className] is loadable — the guard that keeps optional extensions optional. */
internal fun classPresent(className: String): Boolean =
    try {
        Class.forName(className, false, QuiesceTarget::class.java.classLoader)
        true
    } catch (@Suppress("SwallowedException") e: ClassNotFoundException) {
        false
    } catch (@Suppress("SwallowedException") e: LinkageError) {
        false
    }

/**
 * Pauses the Quarkus scheduler: no trigger fires after this returns (`Scheduler.pause()`), while
 * executions already running continue — [InFlightWork] is what waits for those. Only linked after
 * [ENTRY_CLASS] resolved, so services without `quarkus-scheduler` never load it.
 */
internal object SchedulerQuiesce : QuiesceTarget {
    const val ENTRY_CLASS = "io.quarkus.scheduler.Scheduler"

    override fun pause(): String {
        val handle = Arc.container().select(Scheduler::class.java)
        if (!handle.isResolvable) return "scheduler: no bean"
        val scheduler = handle.get()
        if (!scheduler.isStarted) return "scheduler: not started"
        scheduler.pause()
        return "scheduler: paused"
    }
}

/**
 * Stops every incoming messaging channel from admitting new records.
 *
 * Two levers, because neither alone is sufficient:
 * - a channel declared `pausable=true` is paused at the channel ([ChannelRegistry.getPausable]):
 *   downstream demand stops, so the Kafka source stops polling and STAYS paused;
 * - every Kafka consumer is additionally paused at the client ([KafkaClientService]), which stops
 *   the next `poll()` from fetching. This one is best-effort: SmallRye's own backpressure loop
 *   (`pause-if-no-requests`) resumes the consumer once its queue drains, so for a non-pausable
 *   channel it narrows the window rather than closing it. Records already buffered are still
 *   delivered — while the datasource is still open, which is the point.
 *
 * In-flight records are then completed by SmallRye's own `graceful-shutdown` (default true), which
 * runs at `@BeforeDestroyed(ApplicationScoped)` — after `ShutdownEvent`, before any datasource bean
 * is destroyed.
 */
internal object MessagingQuiesce : QuiesceTarget {
    const val ENTRY_CLASS = "io.smallrye.reactive.messaging.ChannelRegistry"
    private const val KAFKA_CLASS = "io.smallrye.reactive.messaging.kafka.KafkaClientService"
    private val PAUSE_WAIT: Duration = Duration.ofSeconds(2)

    override fun pause(): String {
        val registryHandle = Arc.container().select(ChannelRegistry::class.java)
        var pausable = 0
        if (registryHandle.isResolvable) {
            val registry = registryHandle.get()
            for (name in registry.incomingNames) {
                val channel = registry.getPausable(name) ?: continue
                channel.pause()
                pausable++
            }
        }
        val kafka = if (classPresent(KAFKA_CLASS)) pauseKafka() else 0
        return "messaging: $pausable pausable channel(s), $kafka kafka consumer(s) paused"
    }

    private fun pauseKafka(): Int {
        val handle = Arc.container().select(KafkaClientService::class.java)
        if (!handle.isResolvable) return 0
        val service = handle.get()
        var paused = 0
        for (channel in service.consumerChannels) {
            for (consumer in service.getConsumers<Any, Any>(channel)) {
                try {
                    consumer.pause().await().atMost(PAUSE_WAIT)
                    paused++
                } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: RuntimeException) {
                    // A consumer that is closing or not yet assigned cannot be paused; the channel
                    // pause and SmallRye's graceful shutdown still apply. Not worth failing shutdown.
                }
            }
        }
        return paused
    }
}
