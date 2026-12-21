// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.security.KeyPairGenerator
import java.util.Base64

class RegimePostgresTestResource : QuarkusTestResourceLifecycleManager {
    private var postgres: PostgreSQLContainer<*>? = null

    override fun start(): Map<String, String> {
        val pg = PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
            .withDatabaseName("resilience_test")
            .withUsername("openbank")
            .withPassword("synthetic-test-password")
        pg.start()
        postgres = pg
        TestInfrastructureEvidence.record("postgres", POSTGRES_IMAGE, "started")
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val sourceKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val encoder = Base64.getEncoder()
        return mapOf(
            "quarkus.datasource.reactive.url" to
                "vertx-reactive:postgresql://${pg.host}:${pg.firstMappedPort}/resilience_test",
            "quarkus.datasource.jdbc.url" to pg.jdbcUrl,
            "quarkus.datasource.username" to pg.username,
            "quarkus.datasource.password" to pg.password,
            "quarkus.oidc.tenant-enabled" to "false",
            "quarkus.devservices.enabled" to "false",
            "mp.messaging.outgoing.resilience-events-out.connector" to "smallrye-in-memory",
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.resilience.regime-signing.trusted-public-keys" to
                "test-key=${encoder.encodeToString(keys.public.encoded)}",
            "test.regime-signing.private-key" to encoder.encodeToString(keys.private.encoded),
            "openbank.resilience.snapshot-signing.trusted-public-keys" to
                "source-key=${encoder.encodeToString(sourceKeys.public.encoded)}",
            "test.snapshot-signing.private-key" to encoder.encodeToString(sourceKeys.private.encoded),
        )
    }

    override fun stop() {
        postgres?.stop()
        TestInfrastructureEvidence.record("postgres", POSTGRES_IMAGE, "stopped")
    }

    private companion object {
        const val POSTGRES_IMAGE = "postgres:18.6-alpine"
    }
}
