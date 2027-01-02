// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.libs.domain.identifiers.Ids
import io.temporal.activity.Activity

/**
 * Identity of one evaluation of a payment by the admission chain.
 *
 * sanctions-service answers a known idempotency key with the result it stored for it. So every evaluation
 * asks under keys of its own, and a payment that is evaluated again is compared with the lists as they are
 * then. An evaluation is one scheduled activity: Temporal keeps the activity id across the attempts of it,
 * so a retried attempt asks under the same keys. The chain limits how old the shared screening may be.
 */
internal object AdmissionEvaluation {
    /** The workflow run of this activity: the same for all its steps and repeats. Read it like [current]. */
    fun run(): String = runCatching { Activity.getExecutionContext().info.runId }
        .getOrElse { Ids.randomId().toString() }

    /** Read it on the activity's own thread. Outside Temporal every call is an evaluation of its own. */
    fun current(): String = runCatching {
        val info = Activity.getExecutionContext().info
        "${info.runId}:${info.activityId}"
    }.getOrElse { Ids.randomId().toString() }
}
