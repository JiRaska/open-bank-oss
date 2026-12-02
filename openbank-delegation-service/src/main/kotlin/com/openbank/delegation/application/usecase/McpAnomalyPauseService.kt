// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.RevokeDelegationUseCase
import com.openbank.delegation.application.port.`in`.SuspendDelegationCommand
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.McpAnomalyPattern
import com.openbank.delegation.domain.model.McpAnomalyPausePolicy
import com.openbank.delegation.domain.model.McpAnomalySignals
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** What [McpAnomalyPauseService.evaluate] did. */
enum class McpPauseOutcome { NONE, WOULD_PAUSE, PAUSED, NOT_APPLICABLE }

/**
 * Anomaly auto-pause for an MCP_CLIENT grant. Flag `openbank.delegation.mcp-anomaly-pause.enabled`,
 * DEFAULT OFF:
 *  - OFF: a firing pattern is recorded as `would_pause` (metric + log, no party id) and nothing
 *    changes — the shadow baseline for the flag.
 *  - ON: the grant is SUSPENDED through the ordinary [RevokeDelegationUseCase.suspend] with reason
 *    `mcp-anomaly-auto-pause:<PATTERNS>`. No new state: SUSPENDED already refuses reads and
 *    proposals (`isActiveOn`), rejects pending proposals, and emits `DelegationSuspended` (with
 *    `granteeType = MCP_CLIENT` and the reason) on the outbox — the lifecycle event stream G and
 *    notifications consume.
 *
 * Never throws into its caller: a pause failure is logged and counted, the approval is untouched.
 */
@ApplicationScoped
class McpAnomalyPauseService(
    private val lifecycle: RevokeDelegationUseCase,
    private val registry: MeterRegistry?,
    private val enabled: Boolean,
) {
    @Inject
    constructor(
        lifecycle: RevokeDelegationUseCase,
        registry: Instance<MeterRegistry>,
        @ConfigProperty(name = "openbank.delegation.mcp-anomaly-pause.enabled", defaultValue = "false")
        enabled: Boolean,
    ) : this(lifecycle, if (registry.isResolvable) registry.get() else null, enabled)

    suspend fun evaluate(
        grantId: UUID,
        granteeType: DelegationGranteeType,
        status: DelegationStatus,
        signals: McpAnomalySignals,
    ): McpPauseOutcome {
        if (granteeType != DelegationGranteeType.MCP_CLIENT || status != DelegationStatus.ACTIVE) {
            return McpPauseOutcome.NOT_APPLICABLE
        }
        val patterns = McpAnomalyPausePolicy.patterns(signals)
        if (patterns.isEmpty()) return McpPauseOutcome.NONE
        if (!enabled) {
            record("would_pause", patterns)
            LOG.infof("mcp anomaly would pause grant %s: %s (flag off)", grantId, patterns)
            return McpPauseOutcome.WOULD_PAUSE
        }
        return try {
            lifecycle.suspend(SuspendDelegationCommand(grantId, McpAnomalyPausePolicy.reasonFor(patterns)))
            record("paused", patterns)
            McpPauseOutcome.PAUSED
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            record("pause_failed", patterns)
            LOG.warnf("mcp anomaly pause of grant %s failed: %s", grantId, e.javaClass.simpleName)
            McpPauseOutcome.WOULD_PAUSE
        }
    }

    private fun record(decision: String, patterns: Set<McpAnomalyPattern>) {
        val r = registry ?: return
        patterns.forEach { pattern ->
            Counter.builder("openbank.delegation.mcp.anomaly.pause")
                .description("MCP grant anomaly auto-pause decisions (flag default off: would_pause)")
                .tag("decision", decision)
                .tag("pattern", pattern.name)
                .register(r)
                .increment()
        }
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(McpAnomalyPauseService::class.java)
    }
}
