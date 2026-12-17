// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stand-in fetch broker, token endpoint and Prometheus on one real socket, so the REAL broker
 * and inventory adapters (HTTP, JSON-RPC, envelope parse, PromQL response parse) run end to end.
 * [prometheusUp] = false answers 503 for every query (the blind case).
 */
class StubUpstreams : QuarkusTestResourceLifecycleManager {
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/token") { ex ->
            val body = """{"access_token":"stub-token","expires_in":300}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        s.createContext("/api/v1/query", ::handleQuery)
        s.createContext("/mcp") { ex ->
            val req = mapper.readTree(ex.requestBody.readAllBytes())
            val url = req.path("params").path("arguments").path("url").asText()
            fetches.add(url)
            val text = records[url]
            val envelope = linkedMapOf(
                "url" to url,
                "fetched_at" to "2026-12-17T06:00:00Z",
                "sha256" to text?.let { "ab".repeat(32) },
                "outcome" to if (text != null) "FETCHED" else "DENIED",
                "reason" to if (text != null) null else "host not on the caller's allowlist",
                "content" to text?.let { wrap(it) },
            )
            val rpc = mapOf(
                "jsonrpc" to "2.0",
                "id" to req.path("id"),
                "result" to
                    mapOf("content" to listOf(mapOf("type" to "text", "text" to mapper.writeValueAsString(envelope)))),
            )
            val body = mapper.writeValueAsBytes(rpc)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        s.start()
        server = s
        val base = "http://127.0.0.1:${s.address.port}"
        return mapOf(
            "openbank.vuln-intel-watcher.broker.mcp-url" to "$base/mcp",
            "openbank.vuln-intel-watcher.identity.token-url" to "$base/token",
            "openbank.vuln-intel-watcher.inventory.prometheus-url" to base,
        )
    }

    private fun handleQuery(ex: com.sun.net.httpserver.HttpExchange) {
        val q = java.net.URLDecoder.decode(ex.requestURI.rawQuery.substringAfter("query="), Charsets.UTF_8)
        val result: List<Any> = when {
            !prometheusUp -> emptyList()
            q.startsWith("count(") -> if (series.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    mapOf(
                        "metric" to emptyMap<String, String>(),
                        "value" to listOf(0, series.size.toString()),
                    ),
                )
            }
            else -> series.map { mapOf("metric" to it, "value" to listOf(0, "1")) }
        }
        val body = mapper.writeValueAsBytes(
            mapOf(
                "status" to "success",
                "data" to mapOf("resultType" to "vector", "result" to result),
            ),
        )
        ex.sendResponseHeaders(if (prometheusUp) 200 else 503, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    override fun stop() {
        server?.stop(0)
    }

    companion object {
        private val mapper = ObjectMapper()

        @Volatile
        var prometheusUp = true
        val series = CopyOnWriteArrayList<Map<String, String>>()
        val records = ConcurrentHashMap<String, String>()
        val fetches = CopyOnWriteArrayList<String>()

        fun series(cve: String, pkg: String = "openssl") = mapOf(
            "vuln_id" to cve,
            "resource" to pkg,
            "installed_version" to "3.0.1",
            "fixed_version" to "3.0.9",
            "severity" to "Critical",
            "image_repository" to "openbank-ledger",
            "namespace" to "ledger",
        )
    }
}
