// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import org.testcontainers.containers.PostgreSQLContainer

class FactoringPostgresResource : QuarkusTestResourceLifecycleManager {
    private lateinit var postgres: PostgreSQLContainer<*>

    override fun start(): Map<String, String> {
        postgres = PostgreSQLContainer("postgres:18.6-alpine")
            .withDatabaseName("openbank_factoring_test")
            .withUsername("openbank")
            .withPassword("test-secret")
        postgres.start()
        return mapOf(
            "quarkus.datasource.jdbc.url" to postgres.jdbcUrl,
            "quarkus.datasource.username" to "openbank",
            "quarkus.datasource.password" to "test-secret",
            "quarkus.devservices.enabled" to "false",
        )
    }

    override fun stop() = postgres.stop()
}
