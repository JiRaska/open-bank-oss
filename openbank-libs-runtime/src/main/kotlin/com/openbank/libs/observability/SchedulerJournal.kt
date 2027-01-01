// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.observability

import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.scheduler.FailedExecution
import io.quarkus.scheduler.ScheduledExecution
import io.quarkus.scheduler.SkippedExecution
import io.quarkus.scheduler.StartedExecution
import io.quarkus.scheduler.SuccessfulExecution
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Instant
import java.util.UUID

/** Keep scheduler classes out of CDI signatures on services without the optional extension. */
@ApplicationScoped
class SchedulerJournal(
    @ConfigProperty(name = "quarkus.application.name", defaultValue = "unknown")
    private val service: String,
) {
    fun observe(@Observes event: Any) {
        if (event.javaClass.name !in EVENTS) return
        try {
            SchedulerRecord.format(service.removePrefix("openbank-"), event, Instant.now())?.let { LOG.info(it) }
        } catch (_: RuntimeException) {
            LOG.warn("Scheduler observation unavailable")
        }
    }

    private companion object {
        val LOG = Logger.getLogger(SchedulerJournal::class.java)
        val EVENTS = setOf("StartedExecution", "SuccessfulExecution", "FailedExecution", "SkippedExecution")
            .map { "io.quarkus.scheduler.$it" }.toSet()
    }
}

internal object SchedulerRecord {
    private val instance = Ids.randomId()
    private val method = Regex("""(?:^|\.)(\w+)[#.]([\w]+)(?:\(|$)""")
    private val safe = Regex("[a-z0-9-]+")

    fun format(service: String, event: Any, now: Instant): String? {
        val (status, execution) = when (event) {
            is StartedExecution -> "STARTED" to event.execution
            is SuccessfulExecution -> "SUCCEEDED" to event.execution
            is FailedExecution -> "FAILED" to event.execution
            is SkippedExecution -> "SKIPPED" to event.execution
            else -> return null
        }
        if (!safe.matches(service) || execution == null) return null
        return line(service, execution, status, now)
    }

    private fun line(service: String, execution: ScheduledExecution, status: String, now: Instant): String? {
        val trigger = execution.trigger
        val match = method.find(trigger.methodDescription ?: return null) ?: return null
        val name = match.groupValues.drop(1).joinToString(".")
        val key = "$instance/${trigger.id}/${execution.fireTime}/${execution.scheduledFireTime}"
        val id = UUID.nameUUIDFromBytes(key.toByteArray())
        val start = execution.fireTime.toEpochMilli()
        val scheduled = execution.scheduledFireTime.toEpochMilli()
        val next = trigger.nextFireTime?.toEpochMilli() ?: 0L
        return "OBRUN1 Q $service $name $id - $status $scheduled $start ${now.toEpochMilli()} $next END"
    }
}
