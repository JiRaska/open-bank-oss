// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.infrastructure.client

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.agent.domain.proposal.FindingExposure
import com.openbank.agent.domain.proposal.FindingSeverity
import com.openbank.agent.domain.proposal.RoutedFinding
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger

/**
 * Transport-level test for the ADR-0404 hand-off against a throwaway local HTTP server: proves the
 * adapter POSTs a GitHub `repository_dispatch` with the right path, event type and payload, and —
 * the load-bearing property — that it is FAIL-CLOSED: with no token it sends nothing at all.
 */
class GithubRepositoryDispatchAdapterTest {

    private lateinit var server: HttpServer
    private val hits = AtomicInteger(0)
    private var lastMethod: String? = null
    private var lastPath: String? = null
    private var lastBody: String? = null
    private var baseUrl: String = ""

    private val finding = RoutedFinding(
        findingId = "F-1",
        exposure = FindingExposure.EXPLOITABLE,
        severity = FindingSeverity.HIGH,
        proposalId = "11111111-1111-4111-8111-111111111111",
    )

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            hits.incrementAndGet()
            lastMethod = exchange.requestMethod
            lastPath = exchange.requestURI.path
            lastBody = exchange.requestBody.readBytes().decodeToString()
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    private fun adapter(token: Optional<String>, repo: Optional<String>) =
        GithubRepositoryDispatchAdapter(token, repo, baseUrl, ObjectMapper())

    @Test
    fun `dispatches a repository_dispatch with only the opaque id and routing enums`() {
        val ok = adapter(Optional.of("ghp_test"), Optional.of("owner/repo")).dispatch(finding)

        assertThat(ok).isTrue()
        assertThat(hits.get()).isEqualTo(1)
        assertThat(lastMethod).isEqualTo("POST")
        assertThat(lastPath).isEqualTo("/repos/owner/repo/dispatches")
        assertThat(lastBody).contains("\"event_type\":\"redteam-finding\"")
        assertThat(lastBody).contains("\"proposal_id\":\"11111111-1111-4111-8111-111111111111\"")
        assertThat(lastBody).contains("\"exposure\":\"exploitable\"")
        assertThat(lastBody).contains("\"severity\":\"high\"")
        // SECURITY: no attacker free-text on the wire — a public run page / log must never carry
        // the finding title or reproducing test (ADR-0404 fail-closed).
        assertThat(lastBody).doesNotContain("\"title\"")
        assertThat(lastBody).doesNotContain("\"reproducing_test\"")
    }

    @Test
    fun `fails closed and sends nothing when the proposal id is not an opaque token`() {
        val malformed = finding.copy(proposalId = "not an id; <script>")
        val ok = adapter(Optional.of("ghp_test"), Optional.of("owner/repo")).dispatch(malformed)

        assertThat(ok).isFalse()
        assertThat(hits.get()).isZero()
    }

    @Test
    fun `fails closed and sends nothing when the token is absent`() {
        val ok = adapter(Optional.empty(), Optional.of("owner/repo")).dispatch(finding)

        assertThat(ok).isFalse()
        assertThat(hits.get()).isZero()
    }

    @Test
    fun `fails closed when the repo is absent`() {
        val ok = adapter(Optional.of("ghp_test"), Optional.empty()).dispatch(finding)

        assertThat(ok).isFalse()
        assertThat(hits.get()).isZero()
    }

    @Test
    fun `a non-2xx GitHub response is reported as not dispatched, not a leak`() {
        server.removeContext("/")
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(422, -1)
            exchange.close()
        }
        val ok = adapter(Optional.of("ghp_test"), Optional.of("owner/repo")).dispatch(finding)

        assertThat(ok).isFalse()
        assertThat(hits.get()).isEqualTo(1)
    }
}
