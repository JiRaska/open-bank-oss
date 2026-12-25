// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.config

import io.smallrye.config.ConfigMapping
import io.smallrye.config.WithDefault
import java.time.Duration
import java.util.Optional

/**
 * `openbank.vuln-intel-watcher.*`. Every secret is `Optional`: an unseeded value degrades the
 * agent to "reads nothing / records nothing" (each adapter fails closed and says so) instead of
 * CrashLooping the pod at boot (SRCFG00040 / SRCFG00014).
 */
@Suppress("TooManyFunctions") // a config mapping: one accessor per key, not behaviour
@ConfigMapping(prefix = "openbank.vuln-intel-watcher")
interface VulnIntelConfig {
    /** The charter id; also the `agent:<id>` subject the broker sees. */
    @WithDefault("vuln-intel-watcher")
    fun agentId(): String

    /** Kill switch (charter `limits.kill_switch`). false = every run is skipped. Off by default. */
    @WithDefault("false")
    fun enabled(): Boolean

    fun checkCron(): String

    @WithDefault("40000")
    fun tokensPerRun(): Int

    @WithDefault("24")
    fun runsPerDay(): Int

    /** At most this many triage notes per run; the rest is deferred to the next run. */
    @WithDefault("5")
    fun maxNotesPerRun(): Int

    /** OSV records read per run (the broker rate-limits per host; this bounds the run's length). */
    @WithDefault("25")
    fun maxLookupsPerRun(): Int

    /** An advisory published longer ago than this is not "new" (RelevanceRule clause 3). */
    @WithDefault("P30D")
    fun lookback(): Duration

    /**
     * Pause between two OSV lookups. Must stay above the fetch broker's `per-host-min-interval`:
     * a request inside that interval is refused, and the advisory then counts as unverified.
     */
    @WithDefault("PT2.5S")
    fun fetchInterval(): Duration

    @WithDefault("https://api.osv.dev")
    fun osvBaseUrl(): String

    fun inventory(): Inventory

    fun broker(): Broker

    fun identity(): Identity

    fun model(): Model

    fun policy(): Policy

    interface Inventory {
        /** Written by the vuln-findings CronJob, mounted read-only. */
        fun findingsFile(): String

        /** Older than this and the file describes the past: the run is blind. Same bound as admin-ui. */
        @WithDefault("PT3H")
        fun maxAge(): Duration
    }

    interface Broker {
        fun mcpUrl(): String

        @WithDefault("PT60S")
        fun timeout(): Duration
    }

    interface Identity {
        fun tokenUrl(): String

        @WithDefault("openbank-vuln-intel-watcher")
        fun clientId(): String

        fun clientSecret(): Optional<String>
    }

    interface Model {
        fun id(): String

        fun gatewayUrl(): String

        fun apiKey(): Optional<String>

        /** Characters of the advisory record sent to the model per call. */
        @WithDefault("12000")
        fun maxContentChars(): Int
    }

    interface Policy {
        @WithDefault("http://localhost:8181")
        fun opaUrl(): String

        @WithDefault("PT2S")
        fun timeout(): Duration
    }
}
