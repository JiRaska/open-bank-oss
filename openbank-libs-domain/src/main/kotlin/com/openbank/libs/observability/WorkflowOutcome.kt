// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.observability

/** The observed outcome of one scheduled workflow run. */
sealed class WorkflowOutcome(val metricValue: String) {
    data class Succeeded(val processed: Int) : WorkflowOutcome("succeeded") {
        init {
            require(processed > 0) { "a successful run must have processed at least one unit" }
        }
    }

    data object NothingToDo : WorkflowOutcome("nothing_to_do")

    data object Degraded : WorkflowOutcome("degraded")

    data object Failed : WorkflowOutcome("failed")
}
