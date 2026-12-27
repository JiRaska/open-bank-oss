// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.domain

import java.security.MessageDigest
import java.time.Instant

/**
 * One finding in one running container, from the restricted findings export (ADR-0408 D3).
 * [pkg] is the vulnerable package name Trivy reports.
 */
data class InventoryEntry(
    val vulnId: String,
    val pkg: String,
    val fixedVersion: String,
    val severity: String,
    val imageRepository: String,
    val namespace: String,
)

/**
 * What the run could see. [Unavailable] and an [Available] with zero reports in total are both
 * BLIND: a run that cannot see what is running must never report "nothing affects us".
 */
sealed interface InventorySnapshot {
    /** [totalReports] counts every scanned container; [critical] are the candidates this run triages. */
    data class Available(val totalReports: Int, val critical: List<InventoryEntry>) : InventorySnapshot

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
) {
    /** The host answered that it has no such record. A refusal, a timeout or a server error is not that. */
    val noSuchRecord: Boolean
        get() = outcome == SourceOutcome.NOT_RENDERABLE && reason == BROKER_NOT_FOUND

    companion object {
        /** The fetch broker's reason for an HTTP 404 (`PlainHttpRenderer`). */
        const val BROKER_NOT_FOUND = "http status 404"
    }
}

/** Where a public record was read. OSV is asked first; the CVE Program only when OSV has no record. */
enum class AdvisorySource(val label: String) { OSV("OSV"), CVE_PROGRAM("CVE Program") }

/** What the relevance rule reads from a public record. Parsed from untrusted JSON; nothing else is kept. */
data class Advisory(val id: String, val aliases: List<String>)

/** What happened to a relevant advisory. A refused or skipped draft is never representable as a recorded one. */
enum class FindingDisposition {
    /** Stored with a triage note: final. */
    RECORDED,

    /** Stored, but the model gave no note: a human can see it, and the next run tries the note again. */
    RECORDED_WITHOUT_NOTE,
    POLICY_DENIED,

    /** No longer written: a finding past the note cap is left unexamined. Kept to read older rows. */
    DEFERRED,
    ;

    companion object {
        /** What a reviewer can read. Denials and deferrals are audit rows only. */
        val VISIBLE: Set<FindingDisposition> = setOf(RECORDED, RECORDED_WITHOUT_NOTE)
    }
}

/**
 * A relevant advisory: one CVE, every running place it was seen. ONE note per [vulnId] — the
 * fingerprint is the id alone, so a second image or a second run cannot draft it again.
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

/** The model-written part of the record. Advisory only: it can neither cause nor suppress a finding. */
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
 * How a started run ended. Only SUCCEEDED means every critical CVE without a note was looked up, so
 * only then does "no findings" mean "nothing found". PARTIAL left some of them open; DEGRADED saw or
 * delivered nothing. An unfinished run (a crash) has none, which readers show as such.
 */
enum class RunOutcome { SUCCEEDED, PARTIAL, DEGRADED }

/** The latest run that started. [outcome] null = it has not finished. */
data class LastRun(val startedAt: Instant, val finishedAt: Instant?, val outcome: RunOutcome?, val reason: String?)

/** One CVE as a reviewer reads it: the match, where it runs and the model's note, if there is one. */
data class RecordedFinding(
    val vulnId: String,
    val matchedOn: String,
    val advisoryUrl: String,
    val affectedImages: List<String>,
    val summary: String?,
    val mitigation: String?,
    val modelId: String?,
    val recordedAt: Instant,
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
    val notesRecorded: Int,
    val deferred: Int,
    val tokensUsed: Int,
    val skippedReason: String? = null,
    val blindReason: String? = null,
) {
    /**
     * A run that saw the inventory and read its advisories — and, when it found something
     * relevant, recorded at least one of those findings. A run whose every relevant finding was
     * policy-denied (OPA fail-closed) or deferred delivered nothing and is degraded, never a success.
     */
    val livenessEarned: Boolean
        get() = skippedReason == null &&
            blindReason == null &&
            (candidates == 0 || advisoriesFetched > 0) &&
            (relevant == 0 || notesRecorded > 0)

    val outcome: RunOutcome
        get() = when {
            !livenessEarned -> RunOutcome.DEGRADED
            deferred > 0 || advisoriesUnverified > 0 -> RunOutcome.PARTIAL
            else -> RunOutcome.SUCCEEDED
        }

    /** Counts only, for a reader who must judge how much the run left open. */
    val incompleteReason: String?
        get() = when {
            blindReason != null -> blindReason
            outcome == RunOutcome.SUCCEEDED -> null
            else -> "$deferred not examined or not recorded, $advisoriesUnverified without a readable advisory"
        }

    /** API v1 compatibility: this agent no longer writes to GitHub, so both are always zero. */
    val issuesFiled: Int get() = 0
    val issuesCommented: Int get() = 0
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
