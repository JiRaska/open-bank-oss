// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger

/**
 * ADR-0384 D3 prerequisite, enforced at BOOT: the customer MCP channel (`mcp-channel-in`) may only
 * run in a build that can crypto-shred what it collects. With the channel enabled and any of the
 * four bindings below a stub, the service refuses to start.
 *
 * `@Startup` because `@ApplicationScoped` is lazy (CLAUDE.md): without it this check would run on
 * first use, which for a guard means never. It reads the channel's OWN `enabled` property, with
 * SmallRye's default (`true`), so the switch and the guard cannot disagree about whether the channel
 * is on.
 */
@Startup
@ApplicationScoped
class McpIngestPrerequisite {

    @ConfigProperty(name = "mp.messaging.incoming.mcp-channel-in.enabled", defaultValue = "true")
    var channelEnabled: Boolean = true

    @Inject lateinit var partyRefs: PartyRefDeriver

    @Inject lateinit var cryptoErasure: CryptoErasure

    @Inject lateinit var erasedSubjects: ErasedSubjects

    @Inject lateinit var toolCalls: McpToolCallSink

    private val log = Logger.getLogger(McpIngestPrerequisite::class.java)

    @PostConstruct
    fun verify() {
        val missing = missingPrerequisites()
        if (!channelEnabled) {
            log.infof(
                "customer MCP channel ingest disabled (prerequisites missing: %s)",
                missing.ifEmpty {
                    listOf("none")
                },
            )
            return
        }
        check(missing.isEmpty()) {
            "mcp-channel-in is enabled but this build cannot crypto-shred what it would collect " +
                "(ADR-0384 D3): missing $missing. Build with openbank.analytics.erasure.backend=vault and " +
                "openbank.analytics.sink.type=clickhouse, or disable the channel."
        }
        log.info(
            "customer MCP channel ingest enabled: key holder, shred backend, tombstones and tool-call table present",
        )
    }

    /** Visible for tests. */
    internal fun missingPrerequisites(): List<String> = buildList {
        if (!partyRefs.available) add("party-ref key holder")
        if (!cryptoErasure.performsErasure) add("crypto-shred backend")
        if (!erasedSubjects.durable) add("durable erased_subjects")
        if (!toolCalls.durable) add("durable tool-call table")
    }
}
