// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.testing.evidence.TestInfrastructureEvidence
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.containers.PostgreSQLContainer

class FactoringPostgresResource : QuarkusTestResourceLifecycleManager {
    private lateinit var postgres: PostgreSQLContainer<*>

    override fun start(): Map<String, String> {
        postgres = PostgreSQLContainer(IMAGE)
            .withDatabaseName("openbank_factoring_test")
            .withUsername("openbank")
            .withPassword("test-secret")
            // The operator creates the deployed database with locale C, so the tests use it too.
            .withEnv("POSTGRES_INITDB_ARGS", "--locale=C --encoding=UTF8")
        postgres.start()
        TestInfrastructureEvidence.record("postgres", IMAGE, "started", RESOURCE_SCOPE_ID)
        return mapOf(
            "quarkus.datasource.jdbc.url" to postgres.jdbcUrl,
            "quarkus.datasource.username" to "openbank",
            "quarkus.datasource.password" to "test-secret",
            "quarkus.devservices.enabled" to "false",
        )
    }

    override fun stop() {
        postgres.stop()
        TestInfrastructureEvidence.record("postgres", IMAGE, "stopped", RESOURCE_SCOPE_ID)
    }

    private companion object {
        val RESOURCE_SCOPE_ID = Ids.randomId().toString()
        const val IMAGE = "postgres:18.6-alpine"
    }
}
