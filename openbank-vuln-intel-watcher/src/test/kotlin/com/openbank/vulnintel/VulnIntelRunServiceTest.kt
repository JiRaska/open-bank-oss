// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel

import com.openbank.vulnintel.application.VulnIntelLimits
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.IssueResult
import com.openbank.vulnintel.domain.FindingDisposition
import com.openbank.vulnintel.domain.InventorySnapshot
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
    private val issues = RecordingIssues()
    private val policy = FixedPolicy()
    private val state = MemoryState()

    private fun service(createIssues: Boolean = true, lookups: Int = 25) = VulnIntelRunService(
        inventory, web, notes, issues, policy, state,
        VulnIntelLimits(40000, 1000, 5, lookups, Duration.ofDays(30), createIssues),
        OSV,
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `a new critical advisory whose package runs is filed once, with the OSV url`(): Unit = runBlocking {
        val r = service().run()
        assertThat(r.relevant).isEqualTo(1)
        assertThat(r.issuesFiled).isEqualTo(1)
        assertThat(r.livenessEarned).isTrue()
        assertThat(web.calls).containsExactly("$OSV/v1/vulns/CVE-2026-1000")
        assertThat(issues.calls.single().matchedOn).isEqualTo("package Debian:openssl")
    }

    // --- Blind guard. Falsified by hand: deleting the `totalSeries == 0` branch (or the
    // Unavailable branch) in VulnIntelRunService.run makes these red.
    @Test
    fun `an unreachable inventory is BLIND - no lookups, no filings, no liveness`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Unavailable("prometheus unreachable: ConnectException")
        val r = service().run()
        assertThat(r.blindReason).contains("prometheus unreachable")
        assertThat(r.livenessEarned).isFalse()
        assertThat(web.calls).isEmpty()
        assertThat(issues.calls).isEmpty()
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

    // --- Dedupe guard. Falsified by hand: removing the `state.issueFor(...) == null` filter in
    // run() makes the second run fetch and file again.
    @Test
    fun `a CVE already filed by an earlier run is neither fetched nor filed again`(): Unit = runBlocking {
        service().run()
        web.calls.clear()
        val second = service().run()
        assertThat(second.candidates).isEqualTo(0)
        assertThat(web.calls).isEmpty()
        assertThat(issues.calls).hasSize(1)
    }

    @Test
    fun `an existing VEX triage issue gets a comment, recorded as COMMENTED`(): Unit = runBlocking {
        issues.next = IssueResult.Commented("https://issues.test/vex#c1")
        val r = service().run()
        assertThat(r.issuesCommented).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.COMMENTED)
    }

    @Test
    fun `comments-only phase defers a CVE without a triage issue instead of dropping it`(): Unit = runBlocking {
        issues.next = IssueResult.NotFiled(VulnIntelRunService.CREATE_DISABLED)
        val r = service(createIssues = false).run()
        assertThat(r.deferred).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.DEFERRED)
        issues.next = null
        service().run()
        assertThat(issues.calls).hasSize(2) // retried
    }

    @Test
    fun `a policy deny writes nothing`(): Unit = runBlocking {
        policy.allow = false
        val r = service().run()
        assertThat(issues.calls).isEmpty()
        assertThat(r.deferred).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.NOT_FILED_POLICY_DENIED)
    }

    @Test
    fun `a model that answers nothing cannot suppress the filing`(): Unit = runBlocking {
        notes.answer = null
        val r = service().run()
        assertThat(r.issuesFiled).isEqualTo(1)
        assertThat(issues.calls.single().note).isNull()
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
        assertThat(issues.calls.single().matchedOn).startsWith("CVE id only")
    }

    @Test
    fun `a vuln id that is not a plain advisory id is never put in a url`(): Unit = runBlocking {
        inventory.snapshot = InventorySnapshot.Available(1, listOf(entry("CVE-1/../../evil")))
        service().run()
        assertThat(web.calls).isEmpty()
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

    // Review fix 4b. Falsified by hand: dropping the writerFailures term from livenessEarned
    // makes this green-lit run earn liveness and the test goes red.
    @Test
    fun `a run whose every relevant finding hit an unavailable writer is degraded`(): Unit = runBlocking {
        issues.next = IssueResult.NotFiled("issue list unreadable")
        val r = service().run()
        assertThat(r.relevant).isEqualTo(1)
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.NOT_FILED_WRITER_UNAVAILABLE)
        assertThat(r.livenessEarned).isFalse()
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
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.NOT_FILED_POLICY_DENIED)
        assertThat(r.livenessEarned).isFalse()
    }

    @Test
    fun `a comments-only run that deferred every finding and delivered nothing is degraded`(): Unit = runBlocking {
        issues.next = IssueResult.NotFiled(VulnIntelRunService.CREATE_DISABLED)
        val r = service(createIssues = false).run()
        assertThat(state.rows.single().disposition).isEqualTo(FindingDisposition.DEFERRED)
        assertThat(r.livenessEarned).isFalse()
    }

    @Test
    fun `a comments-only run that delivered a comment is healthy`(): Unit = runBlocking {
        issues.next = IssueResult.Commented("https://issues.test/vex#c1")
        assertThat(service(createIssues = false).run().livenessEarned).isTrue()
    }
}
