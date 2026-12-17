// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.github

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.security.EgressPolicy
import com.openbank.libs.security.EgressRequest
import com.openbank.libs.security.EgressResponse
import com.openbank.libs.security.SafeHttpClient
import com.openbank.vulnintel.application.VulnIntelRunService
import com.openbank.vulnintel.application.port.IssueResult
import com.openbank.vulnintel.application.port.TriageIssuePort
import com.openbank.vulnintel.domain.VulnFinding
import com.openbank.vulnintel.infrastructure.config.VulnIntelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jboss.logging.Logger
import java.net.URI
import java.time.Duration

/**
 * draft.ticket — the agent's only write. Fails closed: no token, an unreadable issue list (cannot
 * prove "no duplicate") or a non-2xx write all answer [IssueResult.NotFiled].
 */
class GitHubIssueAdapter(private val config: VulnIntelConfig) : TriageIssuePort {
    private val log = Logger.getLogger(GitHubIssueAdapter::class.java)
    private val mapper = ObjectMapper()

    private val http: SafeHttpClient by lazy {
        SafeHttpClient(
            EgressPolicy.fromConfig(listOf(URI.create(config.github().apiUrl()).host)),
            connectTimeout = Duration.ofSeconds(CONNECT_SECONDS),
            callTimeout = Duration.ofSeconds(CALL_SECONDS),
        )
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun fileOrComment(finding: VulnFinding, createAllowed: Boolean): IssueResult {
        if (config.github().token().orElse("").isBlank()) {
            log.warnf("github token not seeded — %s NOT filed", finding.vulnId)
            return IssueResult.NotFiled("github token not seeded")
        }
        return try {
            withContext(Dispatchers.IO) { IssueWriter(mapper, ::send).fileOrComment(finding, createAllowed) }
        } catch (ex: Exception) {
            log.warnf("github write for %s failed: %s", finding.vulnId, ex.javaClass.simpleName)
            IssueResult.NotFiled("github call failed: ${ex.javaClass.simpleName}")
        }
    }

    private fun send(method: String, path: String, body: String?): EgressResponse? = http.send(
        EgressRequest(
            method = method,
            url = "${config.github().apiUrl().trimEnd('/')}/repos/${config.github().repo()}$path",
            headers = mapOf(
                "Authorization" to "Bearer ${config.github().token().orElse("")}",
                "User-Agent" to "openbank-vuln-intel-watcher",
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28",
                "Content-Type" to "application/json",
            ),
            body = body?.toByteArray(Charsets.UTF_8),
        ),
    )

    private companion object {
        const val CONNECT_SECONDS = 10L
        const val CALL_SECONDS = 30L
    }
}

/**
 * The dedup lookups and the text, transport-free so they are unit-testable. Order:
 *  1. an issue (open or closed) carrying this CVE's hidden marker — ours, from an earlier run →
 *     DUPLICATE, nothing written;
 *  2. the OPEN `VEX triage: <CVE>` issue that `vex-triage.py` owns (ADR-0030) → ONE comment on it
 *     with the marker, so the triage lifecycle stays in one place;
 *  3. otherwise, only if creation is allowed, one new issue. Its title is deliberately NOT
 *     `VEX triage: …`: vex-triage.py closes any such issue whose CVE is not in its own VEX queue.
 */
internal class IssueWriter(
    private val mapper: ObjectMapper,
    private val send: (method: String, path: String, body: String?) -> EgressResponse?,
) {
    @Suppress("ReturnCount")
    fun fileOrComment(finding: VulnFinding, createAllowed: Boolean): IssueResult {
        val marker = marker(finding.vulnId)
        val ours = list("/issues?state=all&labels=$OWN_LABEL") ?: return IssueResult.NotFiled("issue list unreadable")
        ours.firstOrNull { it.path("body").asText("").contains(marker) }?.let {
            return IssueResult.Duplicate(it.path("html_url").asText())
        }
        val triage =
            list("/issues?state=open&labels=$VEX_LABEL") ?: return IssueResult.NotFiled("issue list unreadable")
        triage.firstOrNull { it.path("title").asText("") == "VEX triage: ${finding.vulnId}" }?.let { issue ->
            val number = issue.path("number").asInt()
            val commented = list("/issues/$number/comments")
                ?: return IssueResult.NotFiled("comment list unreadable")
            commented.firstOrNull { it.path("body").asText("").contains(marker) }?.let {
                return IssueResult.Duplicate(it.path("html_url").asText())
            }
            val c = send("POST", "/issues/$number/comments", mapper.writeValueAsString(mapOf("body" to body(finding))))
            if (c == null || c.status !in OK) return IssueResult.NotFiled("comment answered ${c?.status}")
            return IssueResult.Commented(mapper.readTree(c.bodyAsString()).path("html_url").asText(""))
        }
        if (!createAllowed) return IssueResult.NotFiled(VulnIntelRunService.CREATE_DISABLED)
        val payload = mapper.writeValueAsString(
            mapOf("title" to title(finding), "body" to body(finding), "labels" to LABELS),
        )
        val created = send("POST", "/issues", payload)
        if (created == null ||
            created.status !in OK
        ) {
            return IssueResult.NotFiled("issue create answered ${created?.status}")
        }
        val url = mapper.readTree(created.bodyAsString()).path("html_url").asText("")
        return if (url.isBlank()) IssueResult.NotFiled("issue create returned no url") else IssueResult.Filed(url)
    }

    /** Every page up to [MAX_PAGES], or null when any page is unreadable or the list is longer. */
    @Suppress("ReturnCount")
    private fun list(path: String): List<JsonNode>? {
        val all = mutableListOf<JsonNode>()
        val sep = if ('?' in path) '&' else '?'
        for (page in 1..MAX_PAGES) {
            val r = send("GET", "$path${sep}per_page=$PAGE_SIZE&page=$page", null)
            if (r == null || r.status !in OK) return null
            val items = mapper.readTree(r.bodyAsString())
            if (!items.isArray) return null
            items.forEach { all.add(it) }
            if (items.size() < PAGE_SIZE) return all
        }
        return null
    }

    companion object {
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 5
        private const val MAX_ROWS = 20

        /**
         * Carried ONLY by issues this agent creates, so the dedup list is our own issues and not
         * every security issue in the repo — a shared label would hit the page cap and read as
         * "unreadable" (NotFiled) long before this agent had filed anything.
         */
        const val OWN_LABEL = "vuln-intel"
        const val VEX_LABEL = "vex-triage"
        val LABELS = listOf("governance", "security", "severity:critical", OWN_LABEL)
        private val OK = 200..299

        /** Untrusted text must not mention a user, cross-link an issue or forge the dedup marker. */
        fun inert(text: String): String = text
            .replace("@", "@\u200B")
            .replace("#", "#\u200B")
            .replace("<!--", "<\u200B!--")
            .replace("|", "\\|")

        fun marker(vulnId: String) = "<!-- vuln-intel-watcher:vuln=$vulnId -->"

        fun title(f: VulnFinding): String {
            val pkgs = f.occurrences.map { it.pkg }.distinct()
            return "Vuln intel: ${f.vulnId} in ${inert(pkgs.first())}" +
                if (pkgs.size > 1) " +${pkgs.size - 1}" else ""
        }

        fun body(f: VulnFinding): String = buildString {
            appendLine("Drafted by the `vuln-intel-watcher` agent (ADR-0408 D4). A PROPOSAL for a human:")
            appendLine("the agent changed nothing, wrote no VEX statement and opened no PR.")
            appendLine()
            appendLine("| | |")
            appendLine("|---|---|")
            appendLine("| CVE | `${f.vulnId}` |")
            appendLine("| Advisory | ${f.advisoryUrl} (sha256 `${f.advisorySha256 ?: "-"}`) |")
            appendLine(
                "| Why relevant | ${inert(f.matchedOn)}; CRITICAL in a running image; " +
                    "published inside the lookback window |",
            )
            appendLine()
            appendLine("**Running occurrences (trivy-operator inventory):**")
            appendLine()
            appendLine("| Namespace | Image | Package | Installed | Fixed |")
            appendLine("|---|---|---|---|---|")
            f.occurrences.take(MAX_ROWS).forEach { o ->
                appendLine(
                    "| ${inert(o.namespace)} | ${inert(o.imageRepository)} | ${inert(o.pkg)} | " +
                        "${inert(o.installedVersion)} | ${inert(o.fixedVersion.ifBlank { "none yet" })} |",
                )
            }
            if (f.occurrences.size > MAX_ROWS) appendLine("| … | ${f.occurrences.size - MAX_ROWS} more | | | |")
            appendLine()
            if (f.note != null) {
                appendLine("**Triage note (model-written from untrusted advisory text — check it):**")
                appendLine(inert(f.note.summary).replace("\n", " "))
                appendLine()
                appendLine("**Proposed mitigation:** ${inert(f.note.mitigation).replace("\n", " ")}")
            } else {
                appendLine("_No triage note: the model was unavailable or over this run's token budget._")
            }
            appendLine()
            appendLine("A human records the verdict in the component's OpenVEX overlay (ADR-0030).")
            appendLine()
            append(marker(f.vulnId))
        }
    }
}
