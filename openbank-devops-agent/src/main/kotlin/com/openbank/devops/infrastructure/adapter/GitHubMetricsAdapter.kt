// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.devops.infrastructure.adapter

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.devops.application.port.out.GitHubMetricsPort
import com.openbank.devops.application.port.out.GitHubReadBudget
import com.openbank.devops.infrastructure.config.DevOpsConfig
import com.openbank.libs.security.EgressPolicy
import com.openbank.libs.security.EgressRequest
import com.openbank.libs.security.EgressResolver
import com.openbank.libs.security.EgressResponse
import com.openbank.libs.security.SafeHttpClient
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.ConfigProvider
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * SSDLC signals straight from the GitHub REST API (ADR-0119) — no Prometheus exporter / pushgateway,
 * which keeps the infra footprint minimal and reuses the token the agent already has for proposal PRs.
 *
 *  - D1 (CI pipeline health): failure rate over the most recent completed workflow runs.
 *  - D5 (SSDLC hygiene): count of OPEN `fleet-health` issues — the drift the nightly build/lint jobs file.
 *
 * Boot-safe: token via optional lookup (devops.github.token ← DEVOPS_GITHUB_TOKEN); an un-seeded token
 * or any API error returns null, leaving the detector inert (never noisy). Never logged.
 */
@ApplicationScoped
class GitHubMetricsAdapter(
    private val config: DevOpsConfig,
    private val readBudget: GitHubReadBudget,
    private val clock: Clock,
) : GitHubMetricsPort {

    @Inject
    lateinit var objectMapper: ObjectMapper

    private val log = Logger.getLogger(GitHubMetricsAdapter::class.java)

    private val token: String
        get() = ConfigProvider.getConfig()
            .getOptionalValue("devops.github.token", String::class.java).orElse("")

    /**
     * ADR-0320 P1: the GitHub API URL is configurable, so egress is allow-listed. Default
     * `api.github.com`; a GitHub Enterprise host must be added to `openbank.egress.allowed-hosts`.
     */
    @ConfigProperty(name = "openbank.egress.allowed-hosts", defaultValue = "api.github.com")
    lateinit var allowedHosts: List<String>

    /** Visible for testing: lets a unit test pin a stub host to loopback. */
    internal var resolver: EgressResolver = EgressResolver.SYSTEM

    private val http: SafeHttpClient by lazy {
        SafeHttpClient(
            EgressPolicy.fromConfig(allowedHosts),
            resolver = resolver,
            connectTimeout = Duration.ofSeconds(CONNECT_TIMEOUT_S),
            callTimeout = Duration.ofSeconds(REQUEST_TIMEOUT_S),
        )
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun ciFailureRate(): Double? {
        if (token.isBlank()) return null
        return try {
            val body = get("/actions/runs?per_page=$RUNS_SAMPLE&status=completed") ?: return null
            val runs = objectMapper.readValue(body, WorkflowRunsResponse::class.java).workflowRuns
            if (runs.isEmpty()) return null
            val failures = runs.count { it.conclusion == "failure" }
            failures.toDouble() / runs.size
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            log.warnf("GitHub CI failure-rate query failed: %s", ex.message)
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun openFleetHealthIssues(): Int? {
        if (token.isBlank()) return null
        return try {
            val body = get("/issues?labels=fleet-health&state=open&per_page=$ISSUES_PAGE") ?: return null
            objectMapper.readValue(body, Array<IssueItem>::class.java)
                .count { it.pullRequest == null } // Issues API includes PRs; keep real issues only
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            log.warnf("GitHub fleet-health issues query failed: %s", ex.message)
            null
        }
    }

    private val deliveryHttp: SafeHttpClient by lazy {
        SafeHttpClient(
            EgressPolicy.fromConfig(allowedHosts),
            resolver = resolver,
            connectTimeout = Duration.ofSeconds(DELIVERY_CONNECT_TIMEOUT_S),
            callTimeout = Duration.ofSeconds(DELIVERY_REQUEST_TIMEOUT_S),
        )
    }

    internal suspend fun deliveryPage(path: String): String? =
        if (token.isBlank()) null else get(path, deliveryHttp, observer = true)

    private val profileHttp: SafeHttpClient by lazy {
        SafeHttpClient(
            EgressPolicy.fromConfig(allowedHosts),
            resolver = resolver,
            connectTimeout = Duration.ofSeconds(DELIVERY_CONNECT_TIMEOUT_S),
            callTimeout = Duration.ofSeconds(DELIVERY_REQUEST_TIMEOUT_S),
            maxResponseBytes = PROFILE_MAX_BYTES,
        )
    }

    internal suspend fun profileResponse(path: String): EgressResponse? {
        if (token.isBlank()) return null
        require(path.isEmpty() || path.startsWith("/") && !path.startsWith("//"))
        return request(repositoryUrl(path), profileHttp, observer = true, authenticated = true)
    }

    /** Redirect targets get independent admission and egress checks, and never a bearer token. */
    internal suspend fun profileArchive(url: String): EgressResponse? {
        if (token.isBlank()) return null
        val target = URI(url)
        val api = URI(config.githubApiUrl())
        val sameOrigin = target.scheme == api.scheme && target.host == api.host && target.port == api.port
        require(target.scheme == "https" || sameOrigin)
        require(target.host != null && target.rawUserInfo == null && target.rawFragment == null)
        return request(url, profileHttp, observer = true, authenticated = false)
    }

    internal suspend fun get(path: String, client: SafeHttpClient = http, observer: Boolean = false): String? {
        val response = request(repositoryUrl(path), client, observer, authenticated = true) ?: return null
        return if (response.status !in OK_RANGE) {
            log.warnf("GitHub API %s returned HTTP %d", path, response.status)
            null
        } else {
            response.bodyAsString()
        }
    }

    private fun repositoryUrl(path: String): String =
        "${config.githubApiUrl().trimEnd('/')}/repos/${config.githubOwner()}/${config.githubRepo()}$path"

    private suspend fun request(
        url: String,
        client: SafeHttpClient,
        observer: Boolean,
        authenticated: Boolean,
    ): EgressResponse? {
        if (!readBudget.reserve(observer)) {
            log.debug("GitHub read deferred by the shared request budget or backoff")
            return null
        }
        val response = withContext(Dispatchers.IO) {
            val headers = mutableMapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28",
            )
            if (authenticated) headers["Authorization"] = "Bearer $token"
            client.send(EgressRequest(method = "GET", url = url, headers = headers, body = null))
        }
        GitHubReadBackoff.until(response, Instant.now(clock))?.let { readBudget.deferUntil(it) }
        return response
    }

    private companion object {
        const val DELIVERY_CONNECT_TIMEOUT_S = 2L
        const val DELIVERY_REQUEST_TIMEOUT_S = 3L
        const val CONNECT_TIMEOUT_S = 10L
        const val REQUEST_TIMEOUT_S = 30L
        const val PROFILE_MAX_BYTES = 2 * 1024 * 1024
        const val RUNS_SAMPLE = 50
        const val ISSUES_PAGE = 100
        val OK_RANGE = 200..299
    }
}
