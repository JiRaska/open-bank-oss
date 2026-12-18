// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.domain

import java.time.Duration
import java.time.Instant

/**
 * "Does this advisory plausibly affect what we run?" — the whole rule, deterministic, no model.
 *
 * A CVE is RELEVANT when all of these hold:
 *  1. it is in the running inventory at severity CRITICAL (a trivy-operator `trivy_vulnerability_id`
 *     series — so it is in an image a pod runs now, not merely in a manifest);
 *  2. its OSV record was read through the broker (FETCHED) and names that CVE as its id or alias;
 *  3. the record was published within [lookback] of now — it is NEW. Older criticals are the
 *     CI-side `vex-triage.py` lifecycle's job (ADR-0030), not this agent's;
 *  4. the record's `affected[].package.name` equals a running package name (case-insensitive), OR
 *     the record lists no package at all (an NVD-derived CVE record), in which case the match is on
 *     the CVE id alone and the issue says so.
 *
 * KEV membership is deliberately NOT part of the rule: CISA's KEV feed is ~1.5 MB of JSON, which
 * exceeds the broker's per-call content cap, and KEV escalation of the triage queue already runs
 * hourly in `vex-triage.py` (ADR-0408 S3). Duplicating it here would be a second KEV pipeline.
 */
object RelevanceRule {
    const val CRITICAL = "CRITICAL"

    /** Null = not relevant. Otherwise the human-readable basis of the match, quoted in the issue. */
    fun match(
        vulnId: String,
        advisory: Advisory,
        running: List<InventoryEntry>,
        now: Instant,
        lookback: Duration,
    ): String? {
        val critical = running.filter { it.vulnId == vulnId && it.severity.equals(CRITICAL, ignoreCase = true) }
        val namesThisCve = advisory.id.equals(vulnId, ignoreCase = true) ||
            advisory.aliases.any { it.equals(vulnId, ignoreCase = true) }
        val published = advisory.published
        val isNew = published != null && !published.isBefore(now.minus(lookback))
        val basis = when {
            critical.isEmpty() || !namesThisCve || !isNew -> null
            advisory.packages.isEmpty() -> "CVE id only (the OSV record lists no package)"
            else -> advisory.packages.firstOrNull { (_, name) ->
                critical.any { it.pkg.equals(name, ignoreCase = true) }
            }?.let { (eco, name) -> "package ${ecosystemLabel(eco)}:$name" }
        }
        return basis
    }

    /**
     * The OSV ecosystem is advisory-supplied text that ends up in a GitHub issue body. Only a
     * known ecosystem name is echoed; anything else (markup, a forged dedup marker) becomes
     * "other". The prefix match covers versioned names such as "Debian:12" or "Alpine:v3.20".
     */
    private val KNOWN_ECOSYSTEMS = setOf(
        "AlmaLinux", "Alpine", "Bitnami", "crates.io", "Debian", "GHC", "GitHub Actions", "Go", "Hex",
        "Linux", "Maven", "npm", "NuGet", "openSUSE", "OSS-Fuzz", "Packagist", "Pub", "PyPI", "Red Hat",
        "Rocky Linux", "RubyGems", "SUSE", "SwiftURL", "Ubuntu", "Wolfi", "Chainguard",
    )
    private val VERSIONED = Regex("^[A-Za-z0-9.]{1,20}$")

    fun ecosystemLabel(raw: String): String {
        val base = raw.substringBefore(':')
        val suffix = raw.substringAfter(':', "")
        val known = KNOWN_ECOSYSTEMS.firstOrNull { it == base } ?: return "other"
        return if (suffix.isEmpty()) {
            known
        } else if (VERSIONED.matches(suffix)) {
            "$known:$suffix"
        } else {
            known
        }
    }
}
