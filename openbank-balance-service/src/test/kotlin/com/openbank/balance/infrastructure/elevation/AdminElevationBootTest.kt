// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.elevation

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * ADR-0406 D5, the authoritative production control: starts the packaged application as a separate
 * process, with the environment variable names the Deployment uses. A refusal counts only with our
 * own message, so a start that fails for another reason (database, TLS files) is not a pass. The
 * `sandbox` case proves the same inputs do start the service. Same shape as legal-process's test.
 */
class AdminElevationBootTest {
    @Test
    fun `elevation on without an environment refuses to start`() = assertRefused(null)

    @Test
    fun `elevation on with the environment in another case refuses to start`() = assertRefused("Sandbox")

    @Test
    fun `elevation on in production refuses to start`() = assertRefused("production")

    @Test
    fun `elevation refuses advisory authorization even in sandbox`() {
        val boot = boot("sandbox", authzEnforced = false)
        assertFalse(boot.started, boot.log)
        assertNotEquals(0, boot.exitCode)
        assertTrue(AUTHZ_REFUSAL in boot.log, boot.log)
    }

    @Test
    fun `elevation on in exactly sandbox starts`() {
        val boot = boot("sandbox")
        assertTrue(boot.started, boot.log)
        assertFalse(REFUSAL in boot.log, boot.log)
    }

    private fun assertRefused(environment: String?) {
        val boot = boot(environment)
        assertFalse(boot.started, "started with environment=$environment")
        assertNotEquals(0, boot.exitCode)
        assertTrue(REFUSAL in boot.log, "failed for another reason:\n${boot.log}")
    }

    private class Boot(val started: Boolean, val exitCode: Int?, val log: String)

    private fun boot(environment: String?, authzEnforced: Boolean = true): Boot {
        val jar = File(checkNotNull(System.getProperty("openbank.test.quarkus-run-jar")))
        check(jar.isFile) { "packaged application is missing: $jar" }
        val log = Files.createTempFile("balance-boot", ".log").toFile()
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xmx512m", "-jar", jar.path).redirectErrorStream(true).redirectOutput(log)
            .apply {
                environment().clear()
                environment() += SETTINGS
                environment()["OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED"] = "true"
                environment()["AUTHZ_ENFORCE"] = authzEnforced.toString()
                if (environment != null) environment()["OPENBANK_DEPLOYMENT_ENVIRONMENT"] = environment
            }
            .start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BOOT_TIMEOUT_SECONDS)
            while (process.isAlive && System.nanoTime() < deadline) {
                if (STARTED in log.readText()) {
                    // Still up after its startup work, not merely past the banner.
                    val exited = process.waitFor(SETTLE_SECONDS, TimeUnit.SECONDS)
                    return Boot(!exited, if (exited) process.exitValue() else null, log.readText())
                }
                Thread.sleep(POLL_MILLIS)
            }
            check(!process.isAlive) { "neither started nor exited:\n${log.readText()}" }
            return Boot(false, process.exitValue(), log.readText())
        } finally {
            process.destroyForcibly().waitFor()
            log.delete()
        }
    }

    companion object {
        private const val AUTHZ_REFUSAL = "admin elevation requires authz.enforce=true"
        private const val REFUSAL = "admin elevation is refused: the deployment environment is not exactly 'sandbox'"
        private const val STARTED = "Listening on:"
        private const val BOOT_TIMEOUT_SECONDS = 180L
        private const val SETTLE_SECONDS = 5L
        private const val POLL_MILLIS = 200L

        // The migrations grant to the role `openbank`, so it must exist before the application starts.
        private val postgres = PostgreSQLContainer("postgres:18.6-alpine").withUsername("openbank").also { it.start() }
        private val SETTINGS: Map<String, String> = writeTlsIdentity().let { (certificate, key) ->
            mapOf(
                "QUARKUS_DATASOURCE_JDBC_URL" to postgres.jdbcUrl,
                "QUARKUS_DATASOURCE_REACTIVE_URL" to postgres.jdbcUrl.replace("jdbc:", "vertx-reactive:"),
                "QUARKUS_DATASOURCE_USERNAME" to postgres.username,
                "POSTGRES_PASSWORD" to postgres.password,
                // A closed port: the result must not depend on a service running on this host.
                "QUARKUS_OIDC_AUTH_SERVER_URL" to "http://127.0.0.1:1/realms/none",
                "QUARKUS_OIDC_CLIENT_AUTH_SERVER_URL" to "http://127.0.0.1:1/realms/none",
                "BALANCE_MCP_ISSUER" to "http://127.0.0.1:1/realms/none",
                "BALANCE_MCP_SERVICE_OIDC_URL" to "http://127.0.0.1:1/realms/none",
                "KAFKA_BOOTSTRAP_SERVERS" to "127.0.0.1:1",
                "QUARKUS_REDIS_HOSTS" to "redis://127.0.0.1:1",
                "QUARKUS_HTTP_PORT" to "0",
                "QUARKUS_MANAGEMENT_PORT" to "0",
            ) + listOf("LEGAL_PROCESS").flatMap { authority ->
                listOf(
                    "QUARKUS_TLS_${authority}_AUTHORITY_KEY_STORE_PEM_CLIENT_CERT" to certificate.toString(),
                    "QUARKUS_TLS_${authority}_AUTHORITY_KEY_STORE_PEM_CLIENT_KEY" to key.toString(),
                    "QUARKUS_TLS_${authority}_AUTHORITY_TRUST_STORE_PEM_CERTS" to certificate.toString(),
                )
            }
        }

        /** A throwaway key pair for TLS buckets that only have to load: certificate path to key path. */
        private fun writeTlsIdentity(): Pair<Path, Path> {
            val dir = Files.createTempDirectory("boot-tls")
            val store = dir.resolve("identity.p12")
            val password = "throwaway"
            val keytool = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "boot",
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=boot-test", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
            ).redirectErrorStream(true).start()
            val output = keytool.inputStream.bufferedReader().readText()
            check(keytool.waitFor() == 0) { output }
            val keys = KeyStore.getInstance(store.toFile(), password.toCharArray())
            return writePem(dir, "CERTIFICATE", keys.getCertificate("boot").encoded) to
                writePem(dir, "PRIVATE KEY", keys.getKey("boot", password.toCharArray()).encoded)
        }

        private fun writePem(dir: Path, type: String, der: ByteArray): Path {
            val body = Base64.getMimeEncoder(PEM_LINE, "\n".toByteArray()).encodeToString(der)
            return Files.writeString(dir.resolve("$type.pem"), "-----BEGIN $type-----\n$body\n-----END $type-----\n")
        }

        private const val PEM_LINE = 64

        @JvmStatic
        @AfterAll
        fun stop() = postgres.stop()
    }
}
