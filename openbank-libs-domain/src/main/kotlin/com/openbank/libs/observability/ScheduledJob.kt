// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.observability

import java.time.Instant
import java.time.LocalDate

enum class ScheduledJobSource { QUARKUS, KUBERNETES, TEMPORAL }

enum class ScheduledJobOutcome { RUNNING, SUCCEEDED, FAILED, PARTIAL, SKIPPED, UNKNOWN }

/** Stable within an environment. The owner is a service or namespace, independent of a replica. */
data class ScheduledJobKey(val source: ScheduledJobSource, val owner: String, val name: String)

/** Schedule and outcome evidence can be supplied independently by each scheduler adapter. */
data class ScheduledJob(
    val key: ScheduledJobKey,
    val schedule: String?,
    val timeZone: String?,
    val paused: Boolean?,
    val nextRunAt: Instant?,
    val lastSuccessAt: Instant?,
    val attempts: List<ScheduledJobAttempt>,
    val expectedIntervalSeconds: Long? = null,
)

/** The business date and intended firing time are independent of when an attempt ran. */
data class ScheduledJobAttempt(
    val id: String,
    val scheduledAt: Instant?,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val outcome: ScheduledJobOutcome,
    val businessDate: LocalDate? = null,
    val result: ScheduledJobResult? = null,
)

/** Aggregate domain evidence only. Keep item identifiers and payloads at the owning service. */
data class ScheduledJobResult(val checked: Long, val discrepancies: Long, val status: String)
