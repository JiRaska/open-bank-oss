// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import com.openbank.libs.testing.mtls.ListenerMaterial
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.ProducerConfig
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Runs the production AML, Account, and Balance applications against isolated databases. */
class PaymentHoldAmlResource : QuarkusTestResourceLifecycleManager {
    private val containers = PostgresRedpandaRedisTestResource()
    private val listenerMaterial = ListenerMaterial()
    private val processes = mutableListOf<Process>()
    private var tokenServer: HttpServer? = null

    override fun start(): Map<String, String> {
        containers.init(mapOf("db" to "domestic_hold_e2e"))
        try {
            val config = containers.start()
            prepareBroker(config.getValue("kafka.bootstrap.servers"))
            val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val tls = listenerMaterial.start()
            val balance = startService(
                "balance",
                config,
                keys,
                tls,
                // Balance's %prod client bucket for legal-process (ADR-0406) needs its PEM files to boot.
                listOf("legal-process-authority"),
                listOf("balance-alerts-in", "ledger-events-in", "balance-init-in"),
            )
            val account = startService(
                "account",
                config,
                keys,
                tls,
                listOf("sca-authority", "party-authority", "legal-process-authority"),
                listOf(
                    "restriction-snapshots-in",
                    "party-events-in",
                    "delegation-events-in",
                    "approval-group-revisions-in",
                ),
                mapOf("BALANCE_SERVICE_URL" to balance),
            )
            val base = startService(
                "aml",
                config,
                keys,
                tls,
                listOf("party-authority", "account-authority"),
                listOf("party-events-in", "ledger-events-in", "transaction-events-in"),
                mapOf(
                    "QUARKUS_SCHEDULER_ENABLED" to "true",
                    "AML_PAYMENT_HELD_CONSUMER_ENABLED" to "true",
                    "AML_PARTY_RESOLUTION_ENABLED" to "false",
                    "OPENBANK_OUTBOX_POLL_INTERVAL" to "1s",
                    "OPENBANK_OUTBOX_INITIAL_DELAY" to "1s",
                ),
            )
            val tokens = startTokenServer(token("rail-balance-reader", keys, "ROLE_API", "openbank-domestic-payment"))
            return config + tokens + mapOf(
                "quarkus.rest-client.account-service.url" to account,
                "openbank.test.aml.url" to base,
                "openbank.test.aml.proposer" to token("hold-proposer", keys),
                "openbank.test.aml.confirmer" to token("hold-confirmer", keys),
            )
        } catch (failure: Exception) {
            stop()
            throw failure
        }
    }

    private fun prepareBroker(bootstrap: String) {
        val topics = listOf(
            "openbank.domestic.payment.events",
            "openbank.aml.events",
            "openbank.notification.requests",
            "openbank.accounts.account.created",
            "openbank.balance.events",
            "openbank.oversight-triggers",
            "openbank.dlq.aml.payment-held-in",
            "openbank.dlq.domestic-payment.fraud-hold-resolution-in",
        )
        Admin.create(mapOf(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)).use { admin ->
            admin.createTopics(topics.map { NewTopic(it, 1, 1) }).all().get(30, TimeUnit.SECONDS)
        }
    }

    private fun startService(
        name: String,
        config: Map<String, String>,
        keys: KeyPair,
        tls: Map<String, String>,
        tlsBuckets: List<String>,
        disabledChannels: List<String>,
        overrides: Map<String, String> = emptyMap(),
    ): String {
        val (port, managementPort) = ServerSocket(0).use { http ->
            ServerSocket(0).use { management -> http.localPort to management.localPort }
        }
        val certificate = tls.getValue("quarkus.http.ssl.certificate.files")
        val keyFile = tls.getValue("quarkus.http.ssl.certificate.key-files")
        val tlsOptions = tlsBuckets.flatMap { bucket ->
            listOf(
                "-Dquarkus.tls.$bucket.key-store.pem.client.cert=$certificate",
                "-Dquarkus.tls.$bucket.key-store.pem.client.key=$keyFile",
                "-Dquarkus.tls.$bucket.trust-store.pem.certs=$certificate",
            )
        }
        val channelOptions = disabledChannels.map { channel ->
            "-Dmp.messaging.incoming.$channel.enabled=false"
        }
        val runner = Path.of(System.getProperty("openbank.test.$name.runner")).toAbsolutePath()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val logs = Files.createTempFile("payment-hold-$name-", ".log")
        val process = ProcessBuilder(
            listOf(java, "-Dquarkus.http.port=$port", "-Dquarkus.management.port=$managementPort") +
                tlsOptions + channelOptions + listOf("-jar", runner.toString()),
        )
            .directory(runner.parent.toFile())
            .redirectErrorStream(true)
            .redirectOutput(logs.toFile())
        process.environment().apply {
            clear()
            putAll(serviceEnvironment(name, config, keys) + overrides)
        }
        val running = process.start().also(processes::add)
        val base = "http://127.0.0.1:$port"
        val client = HttpClient.newHttpClient()
        val ready = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$managementPort/q/health/ready"))
            .timeout(Duration.ofSeconds(2)).build()
        val deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos()
        while (running.isAlive && System.nanoTime() < deadline) {
            val status = runCatching { client.send(ready, HttpResponse.BodyHandlers.discarding()).statusCode() }
            if (status.getOrNull() == 200) return base
            Thread.sleep(250)
        }
        error("$name fast-jar failed readiness; inspect $logs")
    }

    private fun serviceEnvironment(name: String, config: Map<String, String>, keys: KeyPair): Map<String, String> {
        val database = "${name}_hold_e2e"
        val jdbc = config.getValue("quarkus.datasource.jdbc.url")
        val user = config.getValue("quarkus.datasource.username")
        val password = config.getValue("quarkus.datasource.password")
        DriverManager.getConnection(jdbc, user, password).use { conn ->
            conn.createStatement().use { it.execute("CREATE DATABASE $database") }
        }
        return mapOf(
            "QUARKUS_HTTP_HOST" to "127.0.0.1",
            "QUARKUS_MANAGEMENT_HOST" to "127.0.0.1",
            "QUARKUS_DATASOURCE_JDBC_URL" to jdbc.substringBeforeLast('/') + "/$database",
            "QUARKUS_DATASOURCE_REACTIVE_URL" to
                config.getValue("quarkus.datasource.reactive.url").substringBeforeLast('/') + "/$database",
            "QUARKUS_DATASOURCE_USERNAME" to user,
            "QUARKUS_DATASOURCE_PASSWORD" to password,
            "QUARKUS_REDIS_HOSTS" to config.getValue("quarkus.redis.hosts"),
            "KAFKA_BOOTSTRAP_SERVERS" to config.getValue("kafka.bootstrap.servers"),
            "QUARKUS_OIDC_PUBLIC_KEY" to Base64.getEncoder().encodeToString(keys.public.encoded),
            "QUARKUS_OIDC_AUTH_SERVER_URL" to "",
            "QUARKUS_OIDC_DISCOVERY_ENABLED" to "false",
            "QUARKUS_OIDC_TOKEN_ISSUER" to ISSUER,
            "QUARKUS_OIDC_TOKEN_AUDIENCE" to AUDIENCE,
            "QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH" to "groups",
            "QUARKUS_OIDC_CLIENT_CLIENT_ENABLED" to "false",
            "QUARKUS_OTEL_SDK_DISABLED" to "true",
            "AUTHZ_ENFORCE" to "false",
            "QUARKUS_SCHEDULER_ENABLED" to "false",
            "QUARKUS_MANAGEMENT_ENABLED" to "true",
        )
    }

    private fun startTokenServer(token: String): Map<String, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                val body = """{"access_token":"$token","token_type":"Bearer","expires_in":300}""".toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        tokenServer = server
        return listOf("", "m2m.").flatMap { client ->
            listOf(
                "quarkus.oidc-client.${client}auth-server-url" to "http://127.0.0.1:${server.address.port}",
                "quarkus.oidc-client.${client}discovery-enabled" to "false",
                "quarkus.oidc-client.${client}token-path" to "/token",
            )
        }.toMap()
    }

    private fun token(
        subject: String,
        keys: KeyPair,
        role: String = "ROLE_COMPLIANCE",
        client: String = "openbank-admin-ui",
    ): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val now = Instant.now().epochSecond
        val header = encoder.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = """
            {"iss":"$ISSUER","aud":"$AUDIENCE","sub":"$subject","azp":"$client",
             "preferred_username":"$subject","person_id":"person-$subject","amr":["pwd","otp"],
             "groups":["$role"],"iat":$now,"exp":${now + 600}}
        """.trimIndent()
        val input = "$header.${encoder.encodeToString(claims.toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keys.private)
            update(input.toByteArray())
        }.sign()
        return "$input.${encoder.encodeToString(signature)}"
    }

    override fun stop() {
        try {
            processes.asReversed().forEach {
                it.destroy()
                if (!it.waitFor(10, TimeUnit.SECONDS)) {
                    it.destroyForcibly()
                    it.waitFor(10, TimeUnit.SECONDS)
                }
            }
        } finally {
            tokenServer?.stop(0)
            listenerMaterial.stop()
            containers.stop()
        }
    }

    private companion object {
        const val ISSUER = "urn:openbank:payment-hold-test"
        const val AUDIENCE = "payment-hold-test"
    }
}
