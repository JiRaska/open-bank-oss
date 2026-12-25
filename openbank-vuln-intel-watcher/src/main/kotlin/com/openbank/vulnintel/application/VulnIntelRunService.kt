// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.application

import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import com.openbank.vulnintel.application.port.InventoryPort
import com.openbank.vulnintel.application.port.TriageNotePort
import com.openbank.vulnintel.application.port.VulnIntelStatePort
import com.openbank.vulnintel.application.port.WebFetchPort
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.InventoryEntry
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.domain.RelevanceRule
import com.openbank.vulnintel.domain.SourceOutcome
import com.openbank.vulnintel.domain.TriageNote
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.domain.VulnIntelAudit
import com.openbank.vulnintel.domain.VulnIntelRunResult
import kotlinx.coroutines.delay
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** The charter limits and run settings (agents.yaml: vuln-intel-watcher.limits). */
data class VulnIntelLimits(
    val tokensPerRun: Int,
    val runsPerDay: Int,
    val maxNotesPerRun: Int,
    val maxLookupsPerRun: Int,
    val lookback: Duration,
    /** Pause between two lookups: the broker refuses, not queues, a request that comes too soon. */
    val fetchInterval: Duration,
)

private class RunTally {
    var fetched = 0
    var unverified = 0
    var relevant = 0
    var recorded = 0
    var deferred = 0
    var tokens = 0
}

/**
 * One vuln-intel run (ADR-0408 D4).
 *
 *  1. Read the running inventory. Unreachable or empty ⇒ the run is BLIND: no lookups, no
 *     findings, and no liveness — never "nothing affects us".
 *  2. Every CRITICAL CVE in it that no earlier run already stored a note for is a candidate; up to
 *     `maxLookupsPerRun` of them get their OSV record read through the broker.
 *  3. [RelevanceRule] decides relevance. The model only drafts the triage note; it is never asked
 *     whether to record, so injected advisory text cannot suppress (or cause) a finding.
 *  4. draft.ticket, after the OPA check: the finding is stored in this agent's own database, which
 *     admin-ui reads for authorised staff. It is never written to GitHub: which CVE runs in which
 *     image is restricted runtime evidence and the tracker is public (ADR-0408).
 */
class VulnIntelRunService(
    private val inventory: InventoryPort,
    private val web: WebFetchPort,
    private val notes: TriageNotePort,
    private val policy: DraftTicketPolicyPort,
    private val state: VulnIntelStatePort,
    private val limits: VulnIntelLimits,
    private val osvBaseUrl: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Volatile
    var killed: Boolean = false

    @Suppress("ReturnCount")
    suspend fun run(): VulnIntelRunResult {
        if (killed) return result(RunTally(), 0, 0, skipped = "kill switch engaged")
        val now = clock.instant()
        val startOfDay = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        if (state.runsStartedSince(startOfDay) >= limits.runsPerDay) {
            return result(RunTally(), 0, 0, skipped = "runs_per_day limit reached")
        }
        val runId = state.recordRunStart(now)
        val outcome = sweep()
        state.recordRunEnd(
            runId,
            clock.instant(),
            outcome.outcome,
            outcome.incompleteReason,
        )
        return outcome
    }

    @Suppress("ReturnCount")
    private suspend fun sweep(): VulnIntelRunResult {
        val snapshot = inventory.snapshot()
        val available = when (snapshot) {
            is InventorySnapshot.Unavailable -> return result(RunTally(), 0, 0, blind = snapshot.reason)
            is InventorySnapshot.Available -> snapshot
        }
        if (available.totalReports == 0) {
            return result(RunTally(), 0, 0, blind = "inventory is empty — no container has a scan report")
        }

        val (readable, malformed) = available.critical.partition { VULN_ID.matches(it.vulnId) }
        val byCve = readable.groupBy { it.vulnId }.toSortedMap()
        val open = byCve.filterKeys { !state.hasNote(VulnFinding.fingerprintOf(it)) }
        val tally = RunTally()
        // An id that may not become a URL is still a critical finding nobody looked up.
        tally.unverified += malformed.distinctBy { it.vulnId }.size
        // Least-recently-examined first (never-examined before anything), id as the tie-break, so a
        // capped run rotates: what was looked at last run goes to the back of the queue.
        val seen = state.lastExamined(open.keys)
        val lookups = open.entries
            .sortedWith(compareBy({ seen[it.key] ?: Instant.MIN }, { it.key }))
            .take(limits.maxLookupsPerRun)
        // At the note cap (or a kill) the rest stays unexamined, so the next run starts with it.
        var examined = 0
        for ((cve, occurrences) in lookups) {
            if (!mayLookUpNext(examined, tally)) break
            examine(cve, occurrences, tally)
            examined++
        }
        tally.deferred += open.size - examined
        return result(tally, available.totalReports, open.size)
    }

    /** Waits out the broker's per-host interval; a kill that arrives during the wait still counts. */
    private suspend fun mayLookUpNext(examined: Int, tally: RunTally): Boolean {
        if (killed || tally.recorded >= limits.maxNotesPerRun) return false
        if (examined > 0) delay(limits.fetchInterval.toMillis())
        return !killed
    }

    private suspend fun examine(cve: String, occurrences: List<InventoryEntry>, tally: RunTally) {
        val url = "${osvBaseUrl.trimEnd('/')}/v1/vulns/$cve"
        val fetch = web.fetch(url)
        val advisory = if (fetch.outcome == SourceOutcome.FETCHED) OsvAdvisoryParser.parse(fetch.content) else null
        if (advisory == null) {
            tally.unverified++
            state.recordExamined(cve, OUTCOME_UNVERIFIED, clock.instant())
            return
        }
        tally.fetched++
        val basis = RelevanceRule.match(cve, advisory, occurrences, clock.instant(), limits.lookback)
        state.recordExamined(cve, if (basis == null) OUTCOME_NOT_RELEVANT else OUTCOME_RELEVANT, clock.instant())
        if (basis == null) return
        tally.relevant++
        deliver(VulnFinding(cve, url, fetch.sha256, basis, occurrences, note = null), fetch, tally)
    }

    private suspend fun draftNote(
        cve: String,
        occurrences: List<InventoryEntry>,
        fetch: com.openbank.vulnintel.domain.SourceFetch,
        tally: RunTally,
    ): TriageNote? {
        if (tally.tokens + notes.maxTokensPerCall > limits.tokensPerRun) return null
        val note = notes.draft(cve, occurrences, fetch) ?: return null
        tally.tokens += note.tokensUsed
        return note
    }

    /** The policy decides before the model is called: a denied finding costs no tokens. */
    private suspend fun deliver(
        match: VulnFinding,
        fetch: com.openbank.vulnintel.domain.SourceFetch,
        tally: RunTally,
    ) {
        val decision = policy.decide()
        if (!decision.allow) {
            tally.deferred++
            state.recordFinding(
                match,
                FindingDisposition.POLICY_DENIED,
                audit(match, "deny: ${decision.reason}", model = false),
            )
            return
        }
        val finding = match.copy(note = draftNote(match.vulnId, match.occurrences, fetch, tally))
        val model = finding.note != null
        val disposition =
            if (model) FindingDisposition.RECORDED else FindingDisposition.RECORDED_WITHOUT_NOTE
        state.recordFinding(finding, disposition, audit(finding, "allow: ${decision.reason}", model, draft = true))
        tally.recorded++
    }

    private fun audit(finding: VulnFinding, policyDecision: String, model: Boolean, draft: Boolean = false) =
        VulnIntelAudit(
            modelId = if (model) notes.modelId else null,
            promptHash = if (model) notes.promptHash else null,
            toolCalls = listOfNotNull("findings.read", "web.fetch", if (draft) "draft.ticket" else null),
            policyDecision = policyDecision,
            vulnId = finding.vulnId,
            advisoryUrl = finding.advisoryUrl,
            affectedImages = finding.occurrences.map { it.imageRepository }.distinct().sorted().joinToString(","),
        )

    private fun result(t: RunTally, series: Int, candidates: Int, skipped: String? = null, blind: String? = null) =
        VulnIntelRunResult(
            inventorySeries = series,
            candidates = candidates,
            advisoriesFetched = t.fetched,
            advisoriesUnverified = t.unverified,
            relevant = t.relevant,
            notesRecorded = t.recorded,
            deferred = t.deferred,
            tokensUsed = t.tokens,
            skippedReason = skipped,
            blindReason = blind,
        )

    companion object {
        const val OUTCOME_UNVERIFIED = "UNVERIFIED"
        const val OUTCOME_NOT_RELEVANT = "NOT_RELEVANT"
        const val OUTCOME_RELEVANT = "RELEVANT"

        /**
         * A vuln id becomes a URL path segment, and it comes from a scan report: only plain
         * advisory-id characters pass, so a report cannot steer the fetch elsewhere.
         */
        val VULN_ID = Regex("^[A-Z][A-Z0-9]{1,9}-[0-9A-Za-z-]{4,40}$")
    }
}
