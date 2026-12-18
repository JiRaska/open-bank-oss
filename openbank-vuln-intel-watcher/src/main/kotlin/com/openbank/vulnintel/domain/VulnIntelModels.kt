// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.domain

import java.security.MessageDigest
import java.time.Instant

/**
 * One row of the running-image inventory: a trivy-operator `trivy_vulnerability_id` series
 * (ADR-0408 D1). [pkg] is the vulnerable package name Trivy reports (the `resource` label).
 */
data class InventoryEntry(
    val vulnId: String,
    val pkg: String,
    val installedVersion: String,
    val fixedVersion: String,
    val severity: String,
    val imageRepository: String,
    val namespace: String,
)

/**
 * What the run could see. [Unavailable] and an [Available] with zero series in total are both
 * BLIND: a run that cannot see what is running must never report "nothing affects us".
 */
sealed interface InventorySnapshot {
    /** [totalSeries] counts every vulnerability series; [critical] are the candidates this run triages. */
    data class Available(val totalSeries: Int, val critical: List<InventoryEntry>) : InventorySnapshot

    data class Unavailable(val reason: String) : InventorySnapshot
}

/** Broker outcome (ADR-0387 D8): its own enum, never a boolean. */
enum class SourceOutcome { FETCHED, DENIED, NOT_RENDERABLE }

/** One `web.fetch` answer. [content] is the broker's untrusted-content envelope, verbatim. */
data class SourceFetch(
    val url: String,
    val outcome: SourceOutcome,
    val sha256: String?,
    val content: String?,
    val reason: String?,
    val fetchedAt: Instant,
)

/** The OSV fields the relevance rule reads. Parsed from untrusted JSON; nothing else is kept. */
data class Advisory(
    val id: String,
    val aliases: List<String>,
    val published: Instant?,
    /** (ecosystem, package name) pairs, as OSV lists them under `affected[].package`. */
    val packages: List<Pair<String, String>>,
)

/** What happened to a relevant advisory. A refused or skipped filing is never representable as a filed one. */
enum class FindingDisposition {
    FILED,
    COMMENTED,
    DUPLICATE,
    NOT_FILED_POLICY_DENIED,
    NOT_FILED_WRITER_UNAVAILABLE,
    DEFERRED,
    ;

    companion object {
        /** Completed outcomes; denials, writer failures and deferrals stay retryable. */
        val TERMINAL_SUCCESSES: Set<FindingDisposition> = setOf(FILED, COMMENTED, DUPLICATE)
    }
}

/**
 * A relevant advisory: one CVE, every running place it was seen. ONE issue per [vulnId] — the
 * fingerprint is the id alone, so a second image or a second run cannot file it again.
 */
data class VulnFinding(
    val vulnId: String,
    val advisoryUrl: String,
    val advisorySha256: String?,
    val matchedOn: String,
    val occurrences: List<InventoryEntry>,
    val note: TriageNote?,
) {
    val fingerprint: String = fingerprintOf(vulnId)

    companion object {
        private const val FINGERPRINT_CHARS = 24

        fun fingerprintOf(vulnId: String): String =
            sha256Hex("vuln-intel|$vulnId".toByteArray()).take(FINGERPRINT_CHARS)
    }
}

/** The model-written part of the issue. Advisory only: it can neither file nor suppress a finding. */
data class TriageNote(val summary: String, val mitigation: String, val tokensUsed: Int)

/** Audit record per finding — the charter's `audit.capture` field set. */
data class VulnIntelAudit(
    val modelId: String?,
    val promptHash: String?,
    val toolCalls: List<String>,
    val policyDecision: String,
    val vulnId: String,
    val advisoryUrl: String,
    val affectedImages: String,
)

/**
 * Run summary. Liveness is earned ONLY when the run could see a non-empty inventory and — if
 * there was anything to look up — read at least one advisory. Everything else is skipped or blind.
 */
data class VulnIntelRunResult(
    val inventorySeries: Int,
    val candidates: Int,
    val advisoriesFetched: Int,
    val advisoriesUnverified: Int,
    val relevant: Int,
    val issuesFiled: Int,
    val issuesCommented: Int,
    val deferred: Int,
    val tokensUsed: Int,
    val skippedReason: String? = null,
    val blindReason: String? = null,
    /** Relevant findings the issue writer could not deliver (GitHub unreachable, no token, refused). */
    val writerFailures: Int = 0,
    /** Relevant findings already on record in GitHub (our marker found) — delivered by an earlier run. */
    val duplicates: Int = 0,
) {
    /** Relevant findings that are on GitHub after this run: filed, commented, or already there. */
    val delivered: Int get() = issuesFiled + issuesCommented + duplicates

    /**
     * A run that saw the inventory and read its advisories — and, when it found something
     * relevant, got at least one of those findings onto GitHub. A run whose every relevant
     * finding was policy-denied (OPA fail-closed), writer-failed or deferred (comments-only phase
     * with no triage issue to comment on) delivered nothing and is degraded, never a success.
     */
    val livenessEarned: Boolean
        get() = skippedReason == null &&
            blindReason == null &&
            (candidates == 0 || advisoriesFetched > 0) &&
            (relevant == 0 || delivered > 0)
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
