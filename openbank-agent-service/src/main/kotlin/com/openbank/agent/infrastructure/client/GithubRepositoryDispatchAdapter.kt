// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.infrastructure.client

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.agent.application.port.out.RedteamFindingRouterPort
import com.openbank.agent.domain.proposal.RoutedFinding
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Optional

/**
 * Fires the ADR-0404 hand-off as a GitHub `repository_dispatch` (event type `redteam-finding`),
 * which drives `.github/workflows/redteam-finding-route.yml`. The router workflow — not this
 * adapter — files the public issue or the private advisory, so this service never needs
 * issue/advisory scope; the token here only needs `repository_dispatch` write.
 *
 * FAIL-CLOSED. Token/repo are [Optional] (never a plain String — a missing plain value throws
 * SRCFG00040 at boot, and an empty one is the SRCFG00014 trap): when either is absent the adapter
 * sends NOTHING and returns false, so an unconfigured environment cannot leak and cannot crash.
 * It never opens a public channel of its own. The channel decision lives in the router + the
 * enforced `redteam-finding-routing` gate; this adapter only transports an opaque proposal id and
 * the two routing enums — never the finding's title or reproducing test (those would leak on a
 * public run page / log), which stay in the private agent HITL inbox.
 */
@ApplicationScoped
class GithubRepositoryDispatchAdapter(
    @ConfigProperty(name = "openbank.redteam.github-token") private val token: Optional<String>,
    @ConfigProperty(name = "openbank.redteam.repo") private val repo: Optional<String>,
    @ConfigProperty(name = "openbank.redteam.github-api-base", defaultValue = "https://api.github.com")
    private val apiBase: String,
    private val objectMapper: ObjectMapper,
) : RedteamFindingRouterPort {

    private val http: HttpClient =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS)).build()

    override fun dispatch(finding: RoutedFinding): Boolean {
        val tokenValue = token.orElse("").trim()
        val repoValue = repo.orElse("").trim()
        if (tokenValue.isEmpty() || repoValue.isEmpty()) {
            log.warn(
                "red-team routing not configured (openbank.redteam.github-token/repo absent); " +
                    "finding {} NOT dispatched — fail-closed, nothing opened",
                finding.findingId,
            )
            return false
        }

        // proposal_id is the only dispatched value that reaches a public surface router-side (issue,
        // advisory, run page). Emit ONLY an opaque token; refuse anything else, fail-closed, so a
        // malformed id can never inject free text into a public issue. The router re-validates the
        // same pattern as its first step; this is the producer half of that invariant.
        if (!PROPOSAL_ID_PATTERN.matches(finding.proposalId)) {
            log.error(
                "red-team routing: proposal id for finding {} is not an opaque token; " +
                    "NOT dispatched — fail-closed",
                finding.findingId,
            )
            return false
        }

        // The dispatch carries NO attacker free-text. On a PUBLIC repo a workflow_dispatch input is
        // shown on the run page and run logs are world-readable, so the finding title / reproducing
        // test must never be on the wire. Send ONLY an opaque proposal id plus the two routing enums;
        // the router decides the channel from `exposure` and references the finding by proposal id.
        // The sensitive detail stays in the private agent HITL inbox. Enforced statically by the
        // redteam-finding-routing gate (router may read only {proposal_id, exposure, severity}).
        val payload = mapOf(
            "event_type" to EVENT_TYPE,
            "client_payload" to mapOf(
                "proposal_id" to finding.proposalId,
                "exposure" to finding.exposure.name.lowercase(),
                "severity" to finding.severity.name.lowercase(),
            ),
        )
        val request = HttpRequest.newBuilder(URI.create("$apiBase/repos/$repoValue/dispatches"))
            .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
            .header("Authorization", "Bearer $tokenValue")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
            .build()

        return runCatching {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            val ok = response.statusCode() in SUCCESS_RANGE
            if (ok) {
                log.info("dispatched red-team finding {} to {} via repository_dispatch", finding.findingId, repoValue)
            } else {
                // A configured-but-failed send is still NOT a public leak; report false, the caller 503s.
                log.error("repository_dispatch for {} returned HTTP {}", finding.findingId, response.statusCode())
            }
            ok
        }.getOrElse { e ->
            log.error("repository_dispatch for ${finding.findingId} failed", e)
            false
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(GithubRepositoryDispatchAdapter::class.java)
        const val EVENT_TYPE = "redteam-finding"

        /** An opaque proposal id: the router re-validates the identical pattern before any use. */
        private val PROPOSAL_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val REQUEST_TIMEOUT_SECONDS = 10L
        private const val HTTP_OK_MIN = 200
        private const val HTTP_OK_MAX = 299
        private val SUCCESS_RANGE = HTTP_OK_MIN..HTTP_OK_MAX
    }
}
