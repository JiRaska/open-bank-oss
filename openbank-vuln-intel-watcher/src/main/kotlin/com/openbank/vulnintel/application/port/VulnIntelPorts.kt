// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.application.port

import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.InventoryEntry
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.domain.LastRun
import com.openbank.vulnintel.domain.RecordedFinding
import com.openbank.vulnintel.domain.RunOutcome
import com.openbank.vulnintel.domain.SourceFetch
import com.openbank.vulnintel.domain.TriageNote
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.domain.VulnIntelAudit
import java.time.Instant
import java.util.UUID

/** The running-image inventory (ADR-0408 D1). Never throws: a failure is [InventorySnapshot.Unavailable]. */
interface InventoryPort {
    suspend fun snapshot(): InventorySnapshot
}

/** `web.fetch` on the fetch broker (ADR-0387 D1). Never throws: a failure is an outcome. */
interface WebFetchPort {
    suspend fun fetch(url: String): SourceFetch
}

/** The model step. It writes the note; it is never asked whether to record. Null = no usable answer. */
interface TriageNotePort {
    suspend fun draft(vulnId: String, occurrences: List<InventoryEntry>, advisory: SourceFetch): TriageNote?

    val modelId: String
    val promptHash: String

    /** Upper bound of one call's tokens, checked against tokens_per_run BEFORE calling. */
    val maxTokensPerCall: Int
}

/** The OPA sidecar decision for `draft.ticket` (ADR-0031 D9 tier/resource grant). Fails closed. */
interface DraftTicketPolicyPort {
    suspend fun decide(): PolicyVerdict
}

data class PolicyVerdict(val allow: Boolean, val reason: String)

interface VulnIntelStatePort {
    /** Whether an earlier run stored this fingerprint WITH a note. One without is tried again. */
    suspend fun hasNote(fingerprint: String): Boolean

    /** Audit row, and for a VISIBLE disposition the proposal itself: this store is its only destination. */
    suspend fun recordFinding(finding: VulnFinding, disposition: FindingDisposition, audit: VulnIntelAudit)

    /** The newest visible row of each CVE, newest first, at most [limit] CVEs. */
    suspend fun recordedFindings(limit: Int): List<RecordedFinding>

    /** The latest started run, or null if none ever started. */
    suspend fun lastRun(): LastRun?

    suspend fun runsStartedSince(since: Instant): Int

    /**
     * When each of these CVEs was last examined (looked up, whatever the outcome). Absent = never.
     * The run orders its lookups by this, oldest first, so a per-run cap rotates through the whole
     * candidate set instead of re-reading the same first N ids forever.
     */
    suspend fun lastExamined(vulnIds: Collection<String>): Map<String, Instant>

    /** Record that [vulnId] was examined at [at] with [outcome] (UNVERIFIED or RELEVANT; older rows also hold NOT_RELEVANT). */
    suspend fun recordExamined(vulnId: String, outcome: String, at: Instant)

    /** Returns the run's id, for [recordRunEnd]. */
    suspend fun recordRunStart(at: Instant): UUID

    suspend fun recordRunEnd(id: UUID, at: Instant, outcome: RunOutcome, reason: String?)
}
