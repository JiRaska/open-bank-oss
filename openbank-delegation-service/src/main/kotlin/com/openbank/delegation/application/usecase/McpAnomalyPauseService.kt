// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.McpGrantPausePort
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.McpAnomalyPattern
import com.openbank.delegation.domain.model.McpAnomalyPausePolicy
import com.openbank.delegation.domain.model.McpAnomalySignals
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** What [McpAnomalyPauseService.evaluate] did. */
enum class McpPauseOutcome { NONE, WOULD_PAUSE, PAUSED, FAILED, SKIPPED_NO_CONNECTION, NOT_APPLICABLE }

/**
 * `openbank.delegation.mcp-anomaly-pause.mode`. Default [SHADOW]: nothing is ever paused, a firing
 * pattern is recorded as `would_pause`. [OFF] skips evaluation entirely (no scans). [ENFORCE]
 * pauses; keep it off until the customer resume and notification are live.
 */
enum class McpAnomalyPauseMode {
    OFF,
    SHADOW,
    ENFORCE,
    ;

    companion object {
        /** Exact, case-sensitive: an unknown value (a typo of ENFORCE included) refuses to boot. */
        fun parse(raw: String): McpAnomalyPauseMode = entries.firstOrNull { it.name == raw.trim() }
            ?: throw IllegalArgumentException(
                "openbank.delegation.mcp-anomaly-pause.mode=$raw is not one of ${entries.joinToString()}",
            )
    }
}

/**
 * Anomaly auto-pause for an MCP_CLIENT grant ([McpAnomalyPauseMode], default SHADOW — never pauses):
 *  - SHADOW: a firing pattern is recorded as `would_pause` (metric + log, no party id) and nothing
 *    changes — the shadow baseline for the flag. OFF does not evaluate at all.
 *  - ENFORCE: every ACTIVE grant of the connection is SUSPENDED ([McpGrantPausePort]) with reason
 *    `mcp-anomaly-auto-pause:<PATTERNS>`, and their pending proposals are rejected. No new state:
 *    SUSPENDED already refuses reads and proposals (`isActiveOn`). The customer resumes it with one
 *    SCA approval ([McpGrantResumeService]). No PARTY lifecycle event is written for an MCP grant
 *    (ADR-0383 D3 dormancy); the MCP lifecycle topic arrives with #17995.
 *
 * Never throws into its caller: a pause failure is logged and counted, the approval is untouched.
 */
@Startup // the mode is validated at boot, not on the first proposal (an @ApplicationScoped bean is lazy)
@ApplicationScoped
class McpAnomalyPauseService(
    private val pauses: McpGrantPausePort,
    private val registry: MeterRegistry?,
    val mode: McpAnomalyPauseMode,
) {
    @Inject
    constructor(
        pauses: McpGrantPausePort,
        registry: Instance<MeterRegistry>,
        @ConfigProperty(name = "openbank.delegation.mcp-anomaly-pause.mode", defaultValue = "SHADOW")
        mode: String,
    ) : this(pauses, if (registry.isResolvable) registry.get() else null, McpAnomalyPauseMode.parse(mode))

    suspend fun evaluate(
        grantId: UUID,
        connectionId: UUID?,
        granteeType: DelegationGranteeType,
        status: DelegationStatus,
        signals: McpAnomalySignals,
    ): McpPauseOutcome {
        if (mode == McpAnomalyPauseMode.OFF ||
            granteeType != DelegationGranteeType.MCP_CLIENT ||
            status != DelegationStatus.ACTIVE
        ) {
            return McpPauseOutcome.NOT_APPLICABLE
        }
        val patterns = McpAnomalyPausePolicy.patterns(signals)
        if (patterns.isEmpty()) return McpPauseOutcome.NONE
        // A grant with no connection (the non-hosted path) could not be resumed by the customer
        // (resume is per connection), so it is never paused: recorded, not acted on.
        if (connectionId == null) {
            record("skipped_no_connection", patterns)
            return McpPauseOutcome.SKIPPED_NO_CONNECTION
        }
        if (mode != McpAnomalyPauseMode.ENFORCE) {
            record("would_pause", patterns)
            LOG.infof("mcp anomaly would pause grant %s: %s (shadow)", grantId, patterns)
            return McpPauseOutcome.WOULD_PAUSE
        }
        return try {
            val paused = pauses.pause(grantId, connectionId, McpAnomalyPausePolicy.reasonFor(patterns))
            record(if (paused > 0) "paused" else "pause_noop", patterns)
            if (paused > 0) McpPauseOutcome.PAUSED else McpPauseOutcome.NONE
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            record("pause_failed", patterns)
            LOG.warnf("mcp anomaly pause of grant %s failed: %s", grantId, e.javaClass.simpleName)
            McpPauseOutcome.FAILED
        }
    }

    /** The evaluation itself failed before any decision (closed label, no pattern). */
    fun recordEvaluationFailed(cause: Throwable) {
        LOG.warnf("mcp anomaly evaluation failed: %s", cause.javaClass.simpleName)
        registry?.let {
            Counter.builder("openbank.delegation.mcp.anomaly.pause")
                .tag("decision", "pause_eval_failed")
                .tag("pattern", "NONE")
                .register(it)
                .increment()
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
