// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.chaos

import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import com.openbank.mcp.DockerRequirement
import com.sun.net.httpserver.HttpServer
import eu.rekawek.toxiproxy.ToxiproxyClient
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.Testcontainers
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.toxiproxy.ToxiproxyContainer
import org.testcontainers.utility.DockerImageName
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Chaos infrastructure for [McpCustomerChaosIT] (#16617 layer 7). Every dependency the customer
 * channel calls crosses ONE Toxiproxy, so a test can cut or slow exactly one of them:
 *
 * - `valkey`  -> a real Valkey with a password (the shared DPoP replay store and D5.3 budgets);
 * - `jwks`    -> an in-JVM stand-in for the customers realm's JWKS endpoint (Keycloak);
 * - `balance` -> an in-JVM stand-in for balance-service's `GET /api/v1/balances/{id}`.
 *
 * The JWKS body is read from [ChaosJwks]'s file on every request, so the test decides which keys
 * the "Keycloak" publishes (a profile and a test class live in different classloaders; a file does
 * not). The in-JVM server is reached by Toxiproxy through Testcontainers' host-port tunnel.
 */
class McpChaosTestResource : QuarkusTestResourceLifecycleManager {
    private val scopeId = UUID.randomUUID().toString()
    private var network: Network? = null
    private var valkey: GenericContainer<*>? = null
    private var toxiproxy: ToxiproxyContainer? = null
    private var stub: HttpServer? = null
    private val jwks = ChaosJwks(Path.of(System.getProperty("user.dir"), "build", "mcp-chaos-it", scopeId, "jwks.json"))

    override fun start(): Map<String, String> {
        DockerRequirement.require("McpCustomerChaosIT")
        return runCatching { startResources() }.getOrElse { failure ->
            runCatching { stop() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun startResources(): Map<String, String> {
        jwks.publish(ChaosJwks.CURRENT)
        val server = HttpServer.create(InetSocketAddress("0.0.0.0", 0), 0).also { stub = it }
        server.createContext(JWKS_PATH) { ex ->
            jwks.recordRequest()
            val body = Files.readAllBytes(jwks.file)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(OK, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext(BALANCES_PATH) { ex ->
            val body = """{"accountId":"${ex.requestURI.path.substringAfterLast('/')}","balances":[]}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(OK, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        // Must precede the Toxiproxy start: the tunnel is set up when a container starts.
        Testcontainers.exposeHostPorts(server.address.port)

        val net = Network.newNetwork().also { network = it }
        GenericContainer(DockerImageName.parse(VALKEY_IMAGE))
            .withNetwork(net).withNetworkAliases("valkey")
            .withCommand("valkey-server", "--requirepass", VALKEY_PASSWORD, "--maxmemory-policy", "noeviction")
            .also { valkey = it }
            .also { started(it, "valkey", VALKEY_IMAGE) }
        val proxy = ToxiproxyContainer(DockerImageName.parse(TOXIPROXY_IMAGE)).withNetwork(net)
            .also { toxiproxy = it }
        started(proxy, "toxiproxy", TOXIPROXY_IMAGE)
        val client = ToxiproxyClient(proxy.host, proxy.controlPort)
        val upstream = "host.testcontainers.internal:${server.address.port}"
        client.createProxy(VALKEY, "0.0.0.0:$VALKEY_PORT", "valkey:6379")
        client.createProxy(JWKS, "0.0.0.0:$JWKS_PORT", upstream)
        client.createProxy(BALANCE, "0.0.0.0:$BALANCE_PORT", upstream)

        fun at(port: Int) = "${proxy.host}:${proxy.getMappedPort(port)}"
        return mapOf(
            "quarkus.redis.hosts" to "redis://${at(VALKEY_PORT)}",
            "quarkus.redis.password" to VALKEY_PASSWORD,
            "quarkus.oidc.customers.auth-server-url" to "http://${at(JWKS_PORT)}$REALM",
            "quarkus.rest-client.balance-service.url" to "http://${at(BALANCE_PORT)}",
            JWKS_FILE_KEY to jwks.file.toString(),
            ADMIN_KEY to "${proxy.host}:${proxy.controlPort}",
        ).flatMap { (k, v) -> listOf(k to v, "%test.$k" to v) }.toMap()
    }

    private fun started(container: GenericContainer<*>, resource: String, image: String) {
        container.start()
        TestInfrastructureEvidence.record(resource, image, "started", scopeId, containerId = container.containerId)
    }

    private fun stopped(container: GenericContainer<*>, resource: String, image: String) {
        val id = container.containerId
        container.stop()
        if (id != null) TestInfrastructureEvidence.record(resource, image, "stopped", scopeId, containerId = id)
    }

    override fun stop() {
        val failures = listOf(
            runCatching { toxiproxy?.let { stopped(it, "toxiproxy", TOXIPROXY_IMAGE) } },
            runCatching { valkey?.let { stopped(it, "valkey", VALKEY_IMAGE) } },
            runCatching { network?.close() },
            runCatching { stub?.stop(0) },
            runCatching { jwks.cleanUp() },
        ).mapNotNull { it.exceptionOrNull() }
        toxiproxy = null
        valkey = null
        network = null
        stub = null
        if (failures.isNotEmpty()) {
            val failure = IllegalStateException("chaos test resource cleanup failed", failures.first())
            failures.drop(1).forEach(failure::addSuppressed)
            throw failure
        }
    }

    companion object {
        const val VALKEY = "mcp-chaos-valkey"
        const val JWKS = "mcp-chaos-jwks"
        const val BALANCE = "mcp-chaos-balance"
        const val ADMIN_KEY = "test.mcp-chaos.proxy-admin"
        const val JWKS_FILE_KEY = "test.mcp-chaos.jwks-file"
        const val REALM = "/realms/openbank-customers"
        private const val JWKS_PATH = "$REALM/protocol/openid-connect/certs"
        private const val BALANCES_PATH = "/api/v1/balances/"
        private const val VALKEY_PORT = 8666
        private const val JWKS_PORT = 8667
        private const val BALANCE_PORT = 8668
        private const val OK = 200
        private const val VALKEY_PASSWORD = "mcp-chaos-it-only-not-a-secret"
        private const val VALKEY_IMAGE = "valkey/valkey:9.1.3-alpine"
        private const val TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.12.0"
    }
}
