// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.application

import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import com.openbank.vulnintel.application.port.InventoryPort
import com.openbank.vulnintel.application.port.IssueResult
import com.openbank.vulnintel.application.port.TriageIssuePort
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** The charter limits and run settings (agents.yaml: vuln-intel-watcher.limits). */
data class VulnIntelLimits(
    val tokensPerRun: Int,
    val runsPerDay: Int,
    val maxIssuesPerRun: Int,
    val maxLookupsPerRun: Int,
    val lookback: Duration,
    /**
     * ADR-0408 phasing: S4 starts with comments only; creating NEW issues is switched on after 30
     * days of measured precision. False = a relevant CVE with no open `VEX triage` issue is
     * DEFERRED (recorded, retried), never silently dropped.
     */
    val createIssues: Boolean,
)

private class RunTally {
    var fetched = 0
    var unverified = 0
    var relevant = 0
    var filed = 0
    var commented = 0
    var deferred = 0
    var writerFailures = 0
    var duplicates = 0
    var tokens = 0
}

/**
 * One vuln-intel run (ADR-0408 D4).
 *
 *  1. Read the running inventory. Unreachable or empty ⇒ the run is BLIND: no lookups, no
 *     findings, and no liveness — never "nothing affects us".
 *  2. Every CRITICAL CVE in it that no earlier run already filed/commented is a candidate; up to
 *     `maxLookupsPerRun` of them get their OSV record read through the broker.
 *  3. [RelevanceRule] decides relevance. The model only drafts the triage note; it is never asked
 *     whether to file, so injected advisory text cannot suppress (or cause) a filing.
 *  4. draft.ticket, after the OPA check: comment on the open `VEX triage: <CVE>` issue, else create
 *     one issue (if `createIssues`). One per CVE, deduplicated in Postgres and by a hidden marker.
 */
class VulnIntelRunService(
    private val inventory: InventoryPort,
    private val web: WebFetchPort,
    private val notes: TriageNotePort,
    private val issues: TriageIssuePort,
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
        state.recordRunStart(now)

        val snapshot = inventory.snapshot()
        val available = when (snapshot) {
            is InventorySnapshot.Unavailable -> return result(RunTally(), 0, 0, blind = snapshot.reason)
            is InventorySnapshot.Available -> snapshot
        }
        if (available.totalSeries == 0) {
            return result(RunTally(), 0, 0, blind = "inventory is empty — trivy-operator reports no series")
        }

        val byCve = available.critical.filter { VULN_ID.matches(it.vulnId) }.groupBy { it.vulnId }.toSortedMap()
        val open = byCve.filterKeys { state.issueFor(VulnFinding.fingerprintOf(it)) == null }
        val tally = RunTally()
        // Least-recently-examined first (never-examined before anything), id as the tie-break, so a
        // capped run rotates: what was looked at last run goes to the back of the queue.
        val seen = state.lastExamined(open.keys)
        val lookups = open.entries
            .sortedWith(compareBy({ seen[it.key] ?: Instant.MIN }, { it.key }))
            .take(limits.maxLookupsPerRun)
        tally.deferred += open.size - lookups.size
        for ((cve, occurrences) in lookups) {
            if (killed) break
            examine(cve, occurrences, tally)
        }
        return result(tally, available.totalSeries, open.size)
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
        val note = draftNote(cve, occurrences, fetch, tally)
        deliver(VulnFinding(cve, url, fetch.sha256, basis, occurrences, note), tally)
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

    private suspend fun deliver(finding: VulnFinding, tally: RunTally) {
        val model = finding.note != null
        if (tally.filed + tally.commented >= limits.maxIssuesPerRun) {
            tally.deferred++
            state.recordFinding(finding, FindingDisposition.DEFERRED, null, audit(finding, "not evaluated", model))
            return
        }
        val decision = policy.decide()
        if (!decision.allow) {
            tally.deferred++
            state.recordFinding(
                finding,
                FindingDisposition.NOT_FILED_POLICY_DENIED,
                null,
                audit(finding, "deny: ${decision.reason}", model),
            )
            return
        }
        val (disposition, url) = when (val r = issues.fileOrComment(finding, limits.createIssues)) {
            is IssueResult.Filed -> FindingDisposition.FILED.also { tally.filed++ } to r.url
            is IssueResult.Commented -> FindingDisposition.COMMENTED.also { tally.commented++ } to r.url
            is IssueResult.Duplicate -> FindingDisposition.DUPLICATE.also { tally.duplicates++ } to r.url
            is IssueResult.NotFiled -> {
                tally.deferred++
                val d = if (r.reason ==
                    CREATE_DISABLED
                ) {
                    FindingDisposition.DEFERRED
                } else {
                    tally.writerFailures++
                    FindingDisposition.NOT_FILED_WRITER_UNAVAILABLE
                }
                d to null
            }
        }
        state.recordFinding(finding, disposition, url, audit(finding, "allow: ${decision.reason}", model, issue = true))
    }

    private fun audit(finding: VulnFinding, policyDecision: String, model: Boolean, issue: Boolean = false) =
        VulnIntelAudit(
            modelId = if (model) notes.modelId else null,
            promptHash = if (model) notes.promptHash else null,
            toolCalls = listOfNotNull("prometheus.query", "web.fetch", if (issue) "draft.ticket" else null),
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
            issuesFiled = t.filed,
            issuesCommented = t.commented,
            deferred = t.deferred,
            tokensUsed = t.tokens,
            skippedReason = skipped,
            blindReason = blind,
            writerFailures = t.writerFailures,
            duplicates = t.duplicates,
        )

    companion object {
        const val OUTCOME_UNVERIFIED = "UNVERIFIED"
        const val OUTCOME_NOT_RELEVANT = "NOT_RELEVANT"
        const val OUTCOME_RELEVANT = "RELEVANT"

        /** Reason the writer gives when only a comment was allowed and no triage issue exists. */
        const val CREATE_DISABLED = "issue creation disabled (ADR-0408 S4 comments-only phase)"

        /**
         * A vuln id becomes a URL path segment, and it comes from a metric label: only plain
         * advisory-id characters pass, so a label cannot steer the fetch elsewhere.
         */
        val VULN_ID = Regex("^[A-Z]{2,10}-[0-9A-Za-z-]{4,40}$")
    }
}
