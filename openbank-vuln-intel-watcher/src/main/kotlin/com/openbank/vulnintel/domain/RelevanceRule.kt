// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.domain

/**
 * "Does this finding get a triage note?" — the whole rule, deterministic, no model.
 *
 * A CVE gets a note when both hold:
 *  1. it is CRITICAL in an image a pod runs now. The inventory hands over nothing else, and the
 *     scanner that wrote it has already matched the vulnerable package and version;
 *  2. a public record read through the broker names that CVE as its id or alias.
 *
 * There is no age limit and no second package match (ADR-0408, amendment 2026-12-25). An old
 * critical that still runs needs a note as much as a new one, and records name packages differently
 * from the scanner (or not at all), so comparing the names again only hid real findings.
 *
 * KEV membership is deliberately NOT part of the rule: CISA's KEV feed is ~1.5 MB of JSON, which
 * exceeds the broker's per-call content cap, and KEV escalation of the triage queue already runs
 * hourly in `vex-triage.py` (ADR-0408 S3). Duplicating it here would be a second KEV pipeline.
 */
object RelevanceRule {
    const val CRITICAL = "CRITICAL"

    /**
     * Null = the record is about something else, so nobody has verified this CVE yet. Otherwise the
     * human-readable basis, stored with the finding. It never echoes text from the record.
     */
    fun match(vulnId: String, advisory: Advisory, source: AdvisorySource): String? {
        val names = (advisory.aliases + advisory.id).any { it.equals(vulnId, ignoreCase = true) }
        return if (names) "critical in a running image; named by the ${source.label} record" else null
    }
}
