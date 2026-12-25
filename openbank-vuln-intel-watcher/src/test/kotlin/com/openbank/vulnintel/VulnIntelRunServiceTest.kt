// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel

import com.openbank.vulnintel.application.AdvisoryHosts
import com.openbank.vulnintel.application.AdvisoryParser
import com.openbank.vulnintel.application.VulnIntelLimits
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.WebFetchPort
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.domain.RunOutcome
import com.openbank.vulnintel.domain.SourceOutcome
import com.openbank.vulnintel.domain.TriageNote
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class VulnIntelRunServiceTest {
    private val now = Instant.parse("2026-12-17T06:00:00Z")
    private val inventory = FakeInventory(InventorySnapshot.Available(10, listOf(entry("CVE-2026-1000"))))
    private val web = FakeWeb().apply { records["CVE-2026-1000"] = osvRecord("CVE-2026-1000") }
    private val notes = FakeNotes()
    private val policy = FixedPolicy()
    private val state = MemoryState()

    private fun service(
        lookups: Int = 25,
        maxNotes: Int = 5,
        source: WebFetchPort = web,
        interval: Duration = Duration.ZERO,
    ) = VulnIntelRunService(
        inventory,
        source,
        notes,
        policy,
        state,
        VulnIntelLimits(40000, 1000, maxNotes, lookups, interval),
        AdvisoryHosts(OSV, CVE_PROGRAM),
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `a running critical CVE is recorded once, with the OSV url`(): Unit = runBlocking {
        val r = service().run()
        assertThat(r.relevant).isEqualTo(1)
        assertThat(r.notesRecorded).isEqualTo(1)
        assertThat(r.livenessEarned).isTrue()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000")
        assertThat(state.rows.single().finding.matchedOn).contains("OSV record")
    }

    // --- Blind guard. Falsified by hand: deleting the `totalReports == 0` branch (or the
    // Unavailable branch) in VulnIntelRunService.run makes these red.
    @Test
    fun `an unreachable inventory is BLIND - no lookups, no findings, no liveness`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Unavailable("findings file is stale")
        val r = service().run()
        assertThat(r.blindReason).contains("stale")
        assertThat(r.livenessEarned).isFalse()
        assertThat(web.calls).isEmpty()
        assertThat(state.rows).isEmpty()
    }

    @Test
    fun `an EMPTY inventory is blind too, never 'nothing affects us'`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(0, emptyList())
        val r = service().run()
        assertThat(r.blindReason).isNotNull()
        assertThat(r.livenessEarned).isFalse()
    }

    @Test
    fun `a run whose every advisory read failed earns no liveness`(): Unit = runBlocking {
        web.records.clear()
        val r = service().run()
        assertThat(r.advisoriesUnverified).isEqualTo(1)
        assertThat(r.livenessEarned).isFalse()
    }

    @Test
    fun `a seeing inventory with no critical candidate is a genuine quiet run`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(10, emptyList())
        assertThat(service().run().livenessEarned).isTrue()
    }

    // --- Dedupe guard. Falsified by hand: removing the `state.hasNote(...)` filter makes the
    // second run fetch and record again.
    @Test
    fun `a CVE with a note from an earlier run is neither fetched nor recorded again`(): Unit = runBlocking {
        service().run()
        web.calls.clear()
        val second = service().run()
        assertThat(second.candidates).isEqualTo(0)
        assertThat(web.calls).isEmpty()
        assertThat(state.rows).hasSize(1)
    }

    @Test
    fun `a policy deny shows nothing to a reviewer and is retried`(): Unit = runBlocking {
        policy.allow = false
        assertThat(service().run().deferred).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.POLICY_DENIED)
        assertThat(FindingDisposition.VISIBLE).doesNotContain(FindingDisposition.POLICY_DENIED)
        policy.allow = true
        assertThat(service().run().notesRecorded).isEqualTo(1)
    }

    @Test
    fun `a model that answers nothing cannot suppress the finding, and the note is tried again`(): Unit = runBlocking {
        notes.answer = null
        assertThat(service().run().notesRecorded).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.RECORDED_WITHOUT_NOTE)
        notes.answer = TriageNote("s", "m", 1)
        service().run()
        assertThat(state.rows.last().disposition).isEqualTo(FindingDisposition.RECORDED)
        assertThat(service().run().candidates).isEqualTo(0)
    }

    @Test
    fun `every run records how it ended`(): Unit = runBlocking {
        service().run()
        assertThat(state.lastRun()?.outcome).isEqualTo(RunOutcome.SUCCEEDED)
        inventory.snapshot = InventorySnapshot.Unavailable("findings file is stale")
        service().run()
        assertThat(state.lastRun()?.outcome).isEqualTo(RunOutcome.DEGRADED)
        assertThat(state.lastRun()?.reason).isEqualTo("findings file is stale")
    }

    // --- The rule. Falsified by hand: restoring the 30-day or the package-name clause makes these red.
    @Test
    fun `an old advisory for a package named differently still gets a note`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] =
            osvRecord("CVE-2026-1000", pkg = "org.example:library", published = "2020-01-01T00:00:00Z")
        assertThat(service().run().notesRecorded).isEqualTo(1)
    }

    @Test
    fun `a record about another CVE verifies nothing, so the run is not SUCCEEDED`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] = osvRecord("GHSA-xxxx-yyyy-zzzz")
        val r = service().run()
        assertThat(r.relevant to r.advisoriesUnverified).isEqualTo(0 to 1)
        assertThat(r.outcome).isNotEqualTo(RunOutcome.SUCCEEDED)
        web.records["CVE-2026-1000"] = osvRecord("GHSA-xxxx-yyyy-zzzz", aliases = listOf("CVE-2026-1000"))
        assertThat(service().run().relevant).isEqualTo(1)
    }

    @Test
    fun `a record that OSV has withdrawn verifies nothing`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] = """{"id":"CVE-2026-1000","withdrawn":"2026-12-11T00:00:00Z"}"""
        val r = service().run()
        assertThat(r.relevant to r.advisoriesUnverified).isEqualTo(0 to 1)
    }

    // --- The second source.
    @Test
    fun `the CVE Program is not asked about a CVE that OSV knows`(): Unit = runBlocking {
        web.programRecords["CVE-2026-1000"] = cveProgramRecord("CVE-2026-1000")
        service().run()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000")
    }

    @Test
    fun `a CVE unknown to OSV is read from the CVE Program, and the finding says so`(): Unit = runBlocking {
        web.records.clear()
        web.programRecords["CVE-2026-1000"] = cveProgramRecord("CVE-2026-1000")
        assertThat(service().run().outcome).isEqualTo(RunOutcome.SUCCEEDED)
        val finding = state.rows.single().finding
        assertThat(finding.advisoryUrl).isEqualTo("$CVE_PROGRAM/api/cve/CVE-2026-1000")
        assertThat(finding.matchedOn).contains("CVE Program record")
    }

    @Test
    fun `an OSV refusal or outage is not 'no record' and never reaches the CVE Program`(): Unit = runBlocking {
        web.records.clear()
        web.programRecords["CVE-2026-1000"] = cveProgramRecord("CVE-2026-1000")
        listOf(
            SourceOutcome.DENIED to "per-host rate limit",
            SourceOutcome.NOT_RENDERABLE to "http status 503",
        ).forEach {
            web.osvMiss = it
            assertThat(service().run().advisoriesUnverified).isEqualTo(1)
        }
        assertThat(web.calls).allMatch { it.startsWith(OSV) }
    }

    @Test
    fun `a rejected, foreign or missing CVE Program record leaves the CVE unverified`(): Unit = runBlocking {
        web.records.clear()
        listOf(
            cveProgramRecord("CVE-2026-1000", state = "REJECTED"),
            cveProgramRecord("CVE-2026-1001"),
            osvRecord("CVE-2026-1000"),
            null,
        ).forEach { record ->
            web.programRecords.clear()
            record?.let { web.programRecords["CVE-2026-1000"] = it }
            val r = service().run()
            assertThat(r.advisoriesUnverified to r.relevant).isEqualTo(1 to 0)
            assertThat(r.livenessEarned).isFalse()
        }
        assertThat(state.rows).isEmpty()
    }

    @Test
    fun `an id that is not a CVE is never sent to the CVE Program`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(1, listOf(entry("GHSA-xxxx-yyyy-zzzz")))
        assertThat(service().run().advisoriesUnverified).isEqualTo(1)
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/GHSA-xxxx-yyyy-zzzz")
    }

    @Test
    fun `text outside the broker envelope is never a record`() {
        assertThat(AdvisoryParser.parseCveProgram(cveProgramRecord("CVE-2026-1000"))).isNull()
        assertThat(
            AdvisoryParser.parseCveProgram(wrap(cveProgramRecord("CVE-2026-1000")))?.id,
        ).isEqualTo("CVE-2026-1000")
    }

    @Test
    fun `a vuln id that is not a plain advisory id is never put in a url`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(1, listOf(entry("CVE-1/../../evil")))
        service().run()
        assertThat(web.calls).isEmpty()
    }

    @Test
    fun `a run that left candidates unexamined is PARTIAL, never SUCCEEDED`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(
            2,
            listOf(entry("CVE-2026-1000"), entry("CVE-2026-1001")),
        )
        service(lookups = 1).run()
        assertThat(state.lastRun()?.outcome).isEqualTo(RunOutcome.PARTIAL)
        assertThat(state.lastRun()?.reason).contains("1 not examined")
    }

    @Test
    fun `a run with one unreadable advisory or a malformed id is PARTIAL`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(2, listOf(entry("CVE-2026-1000"), entry("CVE-2026-9999")))
        service().run()
        assertThat(state.lastRun()?.outcome).isEqualTo(RunOutcome.PARTIAL)
        inventory.snapshot = InventorySnapshot.Available(1, listOf(entry("../../etc")))
        assertThat(service().run().outcome).isEqualTo(RunOutcome.PARTIAL)
    }

    @Test
    fun `at the note cap the rest stays unexamined and goes first next time`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(2, listOf(entry("CVE-2026-1000"), entry("CVE-2026-1001")))
        web.records["CVE-2026-1001"] = osvRecord("CVE-2026-1001")
        val first = service(maxNotes = 1).run()
        assertThat(first.notesRecorded to first.deferred).isEqualTo(1 to 1)
        assertThat(first.outcome).isEqualTo(RunOutcome.PARTIAL)
        assertThat(service(maxNotes = 1).run().notesRecorded).isEqualTo(1)
        assertThat(state.rows.map { it.finding.vulnId }).containsExactly("CVE-2026-1000", "CVE-2026-1001")
    }

    @Test
    fun `a denied finding costs no model call`(): Unit = runBlocking {
        policy.allow = false
        assertThat(service().run().tokensUsed).isZero()
    }

    // Falsified by hand: without the pause between lookups the second and third are refused.
    @Test
    fun `lookups are spaced so the broker's per-host limit refuses none`(): Unit = runBlocking {
        val cves = listOf("CVE-2026-1000", "CVE-2026-1001", "CVE-2026-1002")
        inventory.snapshot = InventorySnapshot.Available(3, cves.map { entry(it) })
        cves.forEach { web.records[it] = osvRecord(it) }
        val limited = RateLimitedWeb(web, minInterval = Duration.ofMillis(300))
        val r = service(source = limited, interval = Duration.ofMillis(350)).run()
        assertThat(r.advisoriesFetched to r.advisoriesUnverified).isEqualTo(3 to 0)
        assertThat(r.outcome).isEqualTo(RunOutcome.SUCCEEDED)
    }

    @Test
    fun `a kill during the pause stops the run before the next lookup`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(2, listOf(entry("CVE-2026-1000"), entry("CVE-2026-1001")))
        val service = service(interval = Duration.ofMillis(500))
        val run = async { service.run() }
        while (web.calls.isEmpty()) delay(5)
        service.killed = true
        assertThat(run.await().deferred).isEqualTo(1)
        assertThat(web.calls).hasSize(1)
    }

    @Test
    fun `lookups beyond the per-run cap are deferred`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(3, listOf(entry("CVE-2026-1000"), entry("CVE-2026-1001")))
        val r = service(lookups = 1).run()
        assertThat(web.calls).hasSize(1)
        assertThat(r.deferred).isEqualTo(1)
    }

    // Review fix 1. Falsified by hand: sorting `lookups` by id only (dropping the lastExamined
    // ordering) or not recording examined CVEs makes run 2 re-read CVE-2026-1000 and this goes red.
    @Test
    fun `a capped run rotates - run 2 examines the CVEs run 1 did not`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(
            3,
            listOf(entry("CVE-2026-1000"), entry("CVE-2026-1001")),
        )
        web.records.clear()
        web.osvMiss = SourceOutcome.DENIED to "per-host rate limit"
        service(lookups = 1).run() // no note for CVE-2026-1000, so it stays a candidate
        service(lookups = 1).run()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000", "$OSV/v1/vulns/CVE-2026-1001")
    }

    // Re-review fix 1. Falsified by hand: restoring the writer-failures-only liveness term lets
    // the first two runs earn liveness and they go red.
    @Test
    fun `a run whose every relevant finding was policy-denied is degraded`(): Unit = runBlocking {
        policy.allow = false
        val r = service().run()
        assertThat(r.relevant).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.POLICY_DENIED)
        assertThat(r.livenessEarned).isFalse()
    }
}
