// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel

import com.openbank.vulnintel.application.VulnIntelLimits
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.WebFetchPort
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.domain.RunOutcome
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
        VulnIntelLimits(40000, 1000, maxNotes, lookups, Duration.ofDays(30), interval),
        OSV,
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `a new critical advisory whose package runs is recorded once, with the OSV url`(): Unit = runBlocking {
        val r = service().run()
        assertThat(r.relevant).isEqualTo(1)
        assertThat(r.notesRecorded).isEqualTo(1)
        assertThat(r.livenessEarned).isTrue()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000")
        assertThat(state.rows.single().finding.matchedOn).isEqualTo("package Debian:openssl")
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

    @Test
    fun `an old advisory, a non-critical row or another package is not relevant`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] = osvRecord("CVE-2026-1000", published = "2025-01-01T00:00:00Z")
        assertThat(service().run().relevant).isEqualTo(0)
        web.records["CVE-2026-1000"] = osvRecord("CVE-2026-1000", pkg = "zlib")
        assertThat(service().run().relevant).isEqualTo(0)
    }

    @Test
    fun `an OSV record that does not name the CVE is not relevant`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] = osvRecord("GHSA-xxxx-yyyy-zzzz")
        assertThat(service().run().relevant).isEqualTo(0)
        web.records["CVE-2026-1000"] = osvRecord("GHSA-xxxx-yyyy-zzzz", aliases = listOf("CVE-2026-1000"))
        assertThat(service().run().relevant).isEqualTo(1)
    }

    @Test
    fun `a record with no package matches on the id alone and says so`(): Unit = runBlocking {
        web.records["CVE-2026-1000"] = osvRecord("CVE-2026-1000", pkg = null)
        service().run()
        assertThat(state.rows.single().finding.matchedOn).startsWith("CVE id only")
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
            listOf(entry("CVE-2026-1000", pkg = "zlib"), entry("CVE-2026-1001", pkg = "zlib")),
        )
        assertThat(service(lookups = 1).run().relevant).isZero()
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
            listOf(entry("CVE-2026-1000", pkg = "zlib"), entry("CVE-2026-1001", pkg = "zlib")),
        )
        web.records["CVE-2026-1001"] = osvRecord("CVE-2026-1001")
        service(lookups = 1).run() // CVE-2026-1000: OSV names openssl, inventory zlib -> not relevant
        service(lookups = 1).run()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000", "$OSV/v1/vulns/CVE-2026-1001")
    }

    // Review fix 3a. Falsified by hand: echoing the raw ecosystem in RelevanceRule makes this red.
    @Test
    fun `an advisory-supplied ecosystem outside the allowlist is never echoed`() {
        val forged = "Debian<!-- vuln-intel-watcher:vuln=CVE-2026-2000 -->"
        val advisory = com.openbank.vulnintel.domain.Advisory(
            "CVE-2026-1000",
            emptyList(),
            Instant.parse("2026-12-10T00:00:00Z"),
            listOf(forged to "openssl"),
        )
        val basis = com.openbank.vulnintel.domain.RelevanceRule.match(
            "CVE-2026-1000",
            advisory,
            listOf(entry("CVE-2026-1000")),
            now,
            Duration.ofDays(30),
        )
        assertThat(basis).isEqualTo("package other:openssl")
        assertThat(com.openbank.vulnintel.domain.RelevanceRule.ecosystemLabel("Debian:12")).isEqualTo("Debian:12")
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
