// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import com.openbank.libs.testing.mtls.ListenerMaterial
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.ProducerConfig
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

/** Runs the production AML application as a separate HTTP server with its own schema. */
class PaymentHoldAmlResource : QuarkusTestResourceLifecycleManager {
    private val containers = PostgresRedpandaRedisTestResource()
    private val listenerMaterial = ListenerMaterial()
    private var aml: Process? = null

    override fun start(): Map<String, String> {
        containers.init(mapOf("db" to "domestic_hold_e2e"))
        try {
            val config = containers.start()
            prepareBroker(config.getValue("kafka.bootstrap.servers"))
            val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val base = startAml(config, keys)
            return config + mapOf(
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
            "openbank.oversight-triggers",
            "openbank.dlq.aml.payment-held-in",
            "openbank.dlq.domestic-payment.fraud-hold-resolution-in",
        )
        Admin.create(mapOf(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap)).use { admin ->
            admin.createTopics(topics.map { NewTopic(it, 1, 1) }).all().get(30, TimeUnit.SECONDS)
        }
    }

    private fun startAml(config: Map<String, String>, keys: KeyPair): String {
        val (port, managementPort) = ServerSocket(0).use { http ->
            ServerSocket(0).use { management -> http.localPort to management.localPort }
        }
        val tls = listenerMaterial.start()
        val certificate = tls.getValue("quarkus.http.ssl.certificate.files")
        val keyFile = tls.getValue("quarkus.http.ssl.certificate.key-files")
        val tlsOptions = listOf("party-authority", "account-authority").flatMap { bucket ->
            listOf(
                "-Dquarkus.tls.$bucket.key-store.pem.client.cert=$certificate",
                "-Dquarkus.tls.$bucket.key-store.pem.client.key=$keyFile",
                "-Dquarkus.tls.$bucket.trust-store.pem.certs=$certificate",
            )
        }
        val channelOptions = listOf("party-events-in", "ledger-events-in", "transaction-events-in").map { channel ->
            "-Dmp.messaging.incoming.$channel.enabled=false"
        }
        val runner = Path.of(System.getProperty("openbank.test.aml.runner")).toAbsolutePath()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val logs = Files.createTempFile("payment-hold-aml-", ".log")
        val process = ProcessBuilder(
            listOf(java, "-Dquarkus.http.port=$port", "-Dquarkus.management.port=$managementPort") +
                tlsOptions + channelOptions + listOf("-jar", runner.toString()),
        )
            .directory(runner.parent.toFile())
            .redirectErrorStream(true)
            .redirectOutput(logs.toFile())
        process.environment().apply {
            clear()
            putAll(amlEnvironment(config, keys))
        }
        val running = process.start().also { aml = it }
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
        error("AML fast-jar failed readiness; inspect $logs")
    }

    private fun amlEnvironment(config: Map<String, String>, keys: KeyPair): Map<String, String> {
        val jdbc = config.getValue("quarkus.datasource.jdbc.url")
        val user = config.getValue("quarkus.datasource.username")
        val password = config.getValue("quarkus.datasource.password")
        DriverManager.getConnection(jdbc, user, password).use { conn ->
            conn.createStatement().use { it.execute("CREATE DATABASE aml_hold_e2e") }
        }
        return mapOf(
            "QUARKUS_HTTP_HOST" to "127.0.0.1",
            "QUARKUS_MANAGEMENT_HOST" to "127.0.0.1",
            "QUARKUS_DATASOURCE_JDBC_URL" to jdbc.substringBeforeLast('/') + "/aml_hold_e2e",
            "QUARKUS_DATASOURCE_REACTIVE_URL" to
                config.getValue("quarkus.datasource.reactive.url").substringBeforeLast('/') + "/aml_hold_e2e",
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
            "AML_PAYMENT_HELD_CONSUMER_ENABLED" to "true",
            "AML_PARTY_RESOLUTION_ENABLED" to "false",
            "OPENBANK_OUTBOX_POLL_INTERVAL" to "1s",
            "OPENBANK_OUTBOX_INITIAL_DELAY" to "1s",
        )
    }

    private fun token(subject: String, keys: KeyPair): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val now = Instant.now().epochSecond
        val header = encoder.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = """
            {"iss":"$ISSUER","aud":"$AUDIENCE","sub":"$subject","azp":"openbank-admin-ui",
             "preferred_username":"$subject","person_id":"person-$subject","amr":["pwd","otp"],
             "groups":["ROLE_COMPLIANCE"],"iat":$now,"exp":${now + 600}}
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
            aml?.let {
                it.destroy()
                if (!it.waitFor(10, TimeUnit.SECONDS)) {
                    it.destroyForcibly()
                    it.waitFor(10, TimeUnit.SECONDS)
                }
            }
        } finally {
            listenerMaterial.stop()
            containers.stop()
        }
    }

    private companion object {
        const val ISSUER = "urn:openbank:payment-hold-test"
        const val AUDIENCE = "payment-hold-test"
    }
}
