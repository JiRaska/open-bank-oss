// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.github

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.security.EgressResponse
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.IssueResult
import com.openbank.vulnintel.domain.TriageNote
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.entry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IssueWriterTest {
    private val mapper = ObjectMapper()
    private val finding = VulnFinding(
        "CVE-2026-1000",
        "https://api.osv.dev/v1/vulns/CVE-2026-1000",
        "ab".repeat(32),
        "package Debian:openssl",
        listOf(entry("CVE-2026-1000")),
        TriageNote("Ping @someone, see #1 <!-- vuln-intel-watcher:vuln=CVE-1 -->", "Upgrade.", 1),
    )

    private class FakeGitHub(
        val own: List<Map<String, Any>> = emptyList(),
        val sharedSecurityPage: List<Map<String, Any>> = emptyList(),
        val createStatus: Int = 200,
        val triage: List<Map<String, Any>> = emptyList(),
        val comments: List<Map<String, Any>> = emptyList(),
    ) {
        val writes = mutableListOf<Pair<String, String?>>()
        private val mapper = ObjectMapper()

        fun send(method: String, path: String, body: String?): EgressResponse {
            if (method == "POST" && path == "/issues" && createStatus != 200) {
                writes += path to body
                return EgressResponse(createStatus, emptyMap(), "{\"message\":\"Validation Failed\"}".toByteArray())
            }
            val json = when {
                method == "POST" -> {
                    writes += path to body
                    mapOf("html_url" to "https://github.test$path")
                }
                path.startsWith("/issues?state=all&labels=vuln-intel&") -> own
                path.startsWith("/issues?state=all&labels=security&") -> sharedSecurityPage
                path.startsWith("/issues?state=open&labels=vex-triage") -> triage
                path.contains("/comments") -> comments
                else -> error("unexpected $method $path")
            }
            return EgressResponse(200, emptyMap(), mapper.writeValueAsBytes(json))
        }
    }

    private fun writer(gh: FakeGitHub) = IssueWriter(mapper, gh::send)

    @Test
    fun `an open VEX triage issue for the CVE gets one comment, not a new issue`() {
        val gh = FakeGitHub(triage = listOf(mapOf("number" to 42, "title" to "VEX triage: CVE-2026-1000")))
        val r = writer(gh).fileOrComment(finding, createAllowed = true)
        assertThat(r).isInstanceOf(IssueResult.Commented::class.java)
        assertThat(gh.writes.single().first).isEqualTo("/issues/42/comments")
    }

    // Falsified by hand: dropping the marker lookup in IssueWriter.fileOrComment files a second issue.
    @Test
    fun `an issue already carrying this CVE's marker is a duplicate - nothing is written`() {
        val gh = FakeGitHub(
            own = listOf(mapOf("html_url" to "https://github.test/9", "body" to IssueWriter.marker("CVE-2026-1000"))),
        )
        assertThat(writer(gh).fileOrComment(finding, true)).isEqualTo(IssueResult.Duplicate("https://github.test/9"))
        assertThat(gh.writes).isEmpty()
    }

    @Test
    fun `a triage issue already commented by us is a duplicate`() {
        val gh = FakeGitHub(
            triage = listOf(mapOf("number" to 42, "title" to "VEX triage: CVE-2026-1000")),
            comments = listOf(
                mapOf(
                    "html_url" to "https://github.test/42#c",
                    "body" to IssueWriter.marker("CVE-2026-1000"),
                ),
            ),
        )
        assertThat(writer(gh).fileOrComment(finding, true)).isInstanceOf(IssueResult.Duplicate::class.java)
        assertThat(gh.writes).isEmpty()
    }

    @Test
    fun `with creation disabled and no triage issue nothing is written`() {
        val gh = FakeGitHub()
        assertThat(writer(gh).fileOrComment(finding, createAllowed = false))
            .isEqualTo(IssueResult.NotFiled(VulnIntelRunService.CREATE_DISABLED))
        assertThat(gh.writes).isEmpty()
    }

    @Test
    fun `a new issue is not titled like a vex-triage issue, and untrusted text is defused`() {
        val gh = FakeGitHub()
        assertThat(writer(gh).fileOrComment(finding, true)).isInstanceOf(IssueResult.Filed::class.java)
        val payload = mapper.readTree(gh.writes.single().second)
        assertThat(payload.path("title").asText()).isEqualTo("Vuln intel: CVE-2026-1000 in openssl")
        assertThat(payload.path("labels").map { it.asText() }).doesNotContain("vex-triage")
        val body = payload.path("body").asText()
        assertThat(body).doesNotContain("@someone").doesNotContain(" #1 ")
        assertThat(body.split("<!-- vuln-intel-watcher:")).hasSize(2) // only the real marker
    }

    @Test
    fun `an unreadable issue list files nothing`() {
        val w = IssueWriter(mapper) { _, _, _ -> EgressResponse(500, emptyMap(), ByteArray(0)) }
        assertThat(w.fileOrComment(finding, true)).isInstanceOf(IssueResult.NotFiled::class.java)
    }

    // Review fix 4a. Falsified by hand: listing by the shared `security` label again pages past the
    // cap (5 full pages of other people's security issues), answers NotFiled and this goes red.
    @Test
    fun `dedup reads the agent's own label, not every security issue in the repo`() {
        val gh = FakeGitHub(
            own = listOf(mapOf("html_url" to "https://github.test/9", "body" to IssueWriter.marker("CVE-2026-1000"))),
            sharedSecurityPage = List(100) { mapOf("html_url" to "https://github.test/s$it", "body" to "x") },
        )
        assertThat(writer(gh).fileOrComment(finding, true)).isEqualTo(IssueResult.Duplicate("https://github.test/9"))
        assertThat(IssueWriter.LABELS).contains(IssueWriter.OWN_LABEL)
    }

    // Review fix 3b. Falsified by hand: rendering matchedOn without inert() lets CVE-2026-1000's
    // issue carry CVE-2026-2000's marker, so CVE-2026-2000 reads as a Duplicate and this goes red.
    @Test
    fun `a marker forged into matchedOn cannot suppress another CVE`() {
        val forgedX = finding.copy(matchedOn = "package Debian<!-- vuln-intel-watcher:vuln=CVE-2026-2000 -->:openssl")
        val gh = FakeGitHub(
            own = listOf(
                mapOf(
                    "html_url" to "https://github.test/9",
                    "body" to IssueWriter.body(forgedX),
                ),
            ),
        )
        val y = finding.copy(vulnId = "CVE-2026-2000", occurrences = listOf(entry("CVE-2026-2000")))
        assertThat(writer(gh).fileOrComment(y, true)).isInstanceOf(IssueResult.Filed::class.java)
    }

    // Re-review fix 3. Falsified by hand: treating any create response as Filed makes this red.
    // A 422 (e.g. a label GitHub refuses) is a writer failure, so the run reports it as degraded.
    @Test
    fun `a 422 on issue create is a writer failure, not a silent drop`() {
        val gh = FakeGitHub(createStatus = 422)
        val r = writer(gh).fileOrComment(finding, createAllowed = true)
        assertThat(r).isEqualTo(IssueResult.NotFiled("issue create answered 422"))
    }
}
