// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.observability

import com.openbank.fraud.application.port.out.McpShadowMetricsPort
import com.openbank.fraud.domain.mcp.McpShadowAssessment
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped

/**
 * `openbank_fraud_mcp_shadow_verdicts_total{verdict,amount_band,model_version}` and
 * `openbank_fraud_mcp_shadow_reasons_total{reason,model_version}`. Every label is a closed enum or
 * the compile-time model version, so cardinality is fixed (no party, client or jkt label).
 */
@ApplicationScoped
class McpShadowMetricsAdapter(private val registry: MeterRegistry) : McpShadowMetricsPort {
    override fun recordShadowDecision(assessment: McpShadowAssessment) {
        Counter.builder("openbank.fraud.mcp.shadow.verdicts")
            .description("Shadow fraud verdicts for MCP-originated proposals (ADR-0384 D5); never enforced")
            .tag("verdict", assessment.verdict.name)
            .tag("amount_band", assessment.amountBand.name)
            .tag("model_version", assessment.modelVersion)
            .register(registry).increment()
        assessment.reasons.forEach { reason ->
            Counter.builder("openbank.fraud.mcp.shadow.reasons")
                .description("Reason codes behind MCP shadow verdicts (ADR-0384 D5)")
                .tag("reason", reason.name)
                .tag("model_version", assessment.modelVersion)
                .register(registry).increment()
        }
    }
}
