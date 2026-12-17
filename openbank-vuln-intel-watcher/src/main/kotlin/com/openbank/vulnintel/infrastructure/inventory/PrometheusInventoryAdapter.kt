// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.inventory

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.vulnintel.application.port.InventoryPort
import com.openbank.vulnintel.domain.InventoryEntry
import com.openbank.vulnintel.domain.InventorySnapshot
import com.openbank.vulnintel.infrastructure.config.VulnIntelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jboss.logging.Logger
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The running inventory from Prometheus: trivy-operator's `trivy_vulnerability_id` series
 * (ADR-0408 D1; one series per vulnerability per running image). Two instant queries, both
 * read-only: the total series count (zero or absent ⇒ BLIND) and the CRITICAL rows.
 *
 * Fails BLIND, never clean: an unreachable Prometheus, a non-2xx, a `status` other than
 * `success`, or an unparseable body all answer [InventorySnapshot.Unavailable].
 */
class PrometheusInventoryAdapter(private val config: VulnIntelConfig) : InventoryPort {
    private val log = Logger.getLogger(PrometheusInventoryAdapter::class.java)
    private val mapper = ObjectMapper()
    private val http by lazy { HttpClient.newBuilder().connectTimeout(config.inventory().timeout()).build() }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override suspend fun snapshot(): InventorySnapshot = try {
        withContext(Dispatchers.IO) {
            val total =
                query(TOTAL_QUERY) ?: return@withContext InventorySnapshot.Unavailable("prometheus query failed")
            val count = total.firstOrNull()?.path("value")?.path(1)?.asText()?.toDoubleOrNull()?.toInt() ?: 0
            if (count == 0) return@withContext InventorySnapshot.Available(0, emptyList())
            val rows =
                query(CRITICAL_QUERY) ?: return@withContext InventorySnapshot.Unavailable("prometheus query failed")
            InventorySnapshot.Available(count, rows.mapNotNull(::entry))
        }
    } catch (ex: Exception) {
        log.warnf("inventory read failed: %s", ex.javaClass.simpleName)
        InventorySnapshot.Unavailable("prometheus unreachable: ${ex.javaClass.simpleName}")
    }

    private fun query(promql: String): List<JsonNode>? {
        val url = "${config.inventory().prometheusUrl().trimEnd('/')}/api/v1/query?query=" +
            URLEncoder.encode(promql, Charsets.UTF_8)
        val response = http.send(
            HttpRequest.newBuilder(URI.create(url)).timeout(config.inventory().timeout()).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() !in OK) return null
        val body = mapper.readTree(response.body())
        if (body.path("status").asText() != "success") return null
        val result = body.path("data").path("result")
        return if (result.isArray) result.toList() else null
    }

    private fun entry(series: JsonNode): InventoryEntry? {
        val m = series.path("metric")
        val id = m.path("vuln_id").asText("")
        if (id.isBlank()) return null
        return InventoryEntry(
            vulnId = id,
            pkg = m.path("resource").asText(""),
            installedVersion = m.path("installed_version").asText(""),
            fixedVersion = m.path("fixed_version").asText(""),
            severity = m.path("severity").asText("").uppercase(),
            imageRepository = m.path("image_repository").asText(""),
            namespace = m.path("namespace").asText(""),
        )
    }

    companion object {
        const val TOTAL_QUERY = "count(trivy_vulnerability_id)"
        const val CRITICAL_QUERY = "trivy_vulnerability_id{severity=~\"(?i)critical\"}"
        private val OK = 200..299
    }
}
