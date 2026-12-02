// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.port.out

import com.openbank.fraud.domain.mcp.McpShadowAssessment

/** Bounded shadow-verdict distribution for the MCP channel: labels are closed enums only, never a party or client. */
fun interface McpShadowMetricsPort {
    fun recordShadowDecision(assessment: McpShadowAssessment)
}
