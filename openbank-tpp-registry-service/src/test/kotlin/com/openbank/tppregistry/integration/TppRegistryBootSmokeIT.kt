// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tppregistry.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Boot smoke test guarding the "released-but-never-booted" defect class.
 *
 * tpp-registry-service is a released component (version.txt) with no GitOps deployment and
 * previously had zero @QuarkusTest, so boot/config defects could only surface in production. The
 * same class bit psd2-service (#1163 missing runtime DB extensions, #1170 a duplicate YAML key
 * dropping the HTTP port). This IT boots the full app on a Testcontainers Postgres + Valkey, runs
 * Flyway, and asserts the readiness probe is UP and the service-info endpoint answers — the two
 * signals that prove the wiring, config and migrations survive a real boot. Mirrors
 * clearing/interest/sdd's per-job Testcontainers IT (issue #578).
 *
 * The lone `@Channel("tpp-events-out")` Kafka emitter is swapped to the in-memory connector so no
 * broker is needed and the readiness probe carries no Kafka health check.
 */
@QuarkusTest
@QuarkusTestResource(TppRegistryBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_tpp_registry_it")],
)
class TppRegistryBootSmokeIT {

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        // The blacklist endpoint carries @Authorize. Advisory mode isolates its business error
        // mapping from the absent OPA sidecar; authorization itself is covered by security tests.
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("tpp-events-out") + mapOf("authz.enforce" to "false")

        override fun stop() = InMemoryConnector.clear()
    }

    @Test
    fun `the app boots and the readiness probe reports UP`() {
        Given { this } When { get("/q/health/ready") } Then { statusCode(200) }
    }

    @Test
    fun `the service-info endpoint answers on the configured HTTP port`() {
        val body = (Given { this } When { get("/api/v1/info") } Then { statusCode(200) }).extract().body().asString()
        assertThat(body).contains("openbank-tpp-registry-service")
    }

    @Test
    @TestSecurity(user = "error-it", roles = ["ROLE_API"])
    fun `missing TPP preserves the legacy body and adds the typed error contract`() {
        val tppId = "CZ-CNB-MISSING-${UUID.randomUUID().toString().take(8)}"

        val before = Instant.now()
        val response = Given { this } When { get("/api/v1/tpp-registry/$tppId") } Then {
            statusCode(404)
            contentType("application/json")
            body("error", equalTo("NOT_FOUND"))
            body("message", equalTo("TPP $tppId not found"))
            body("code", equalTo("TPP_NOT_FOUND"))
            body("type", equalTo("urn:openbank:error:tpp-not-found"))
            body("title", equalTo("The third party provider does not exist"))
            body("status", equalTo(404))
            body("detail", equalTo("TPP $tppId not found"))
            body("retryable", equalTo(false))
            body("instance", notNullValue())
            body("correlationId", notNullValue())
            body("traceId", notNullValue())
        }
        val after = Instant.now()
        val json = response.extract().body().jsonPath()
        val correlationId = json.getString("correlationId")
        assertThat(Instant.parse(json.getString("timestamp"))).isBetween(before, after)
        assertThat(json.getString("instance")).isEqualTo("urn:openbank:error-occurrence:$correlationId")
        assertThat(json.getString("traceId")).isEqualTo(correlationId)
    }

    @Test
    @TestSecurity(user = "error-it", roles = ["ROLE_API"])
    fun `missing TPP negotiates problem json without changing identifier relationships`() {
        val tppId = "CZ-CNB-MISSING-${UUID.randomUUID().toString().take(8)}"

        val response = Given {
            header("Accept", "application/problem+json, application/json")
        } When {
            get("/api/v1/tpp-registry/$tppId")
        } Then {
            statusCode(404)
            contentType("application/problem+json")
            body("code", equalTo("TPP_NOT_FOUND"))
            body("error", equalTo("NOT_FOUND"))
            body("message", equalTo("TPP $tppId not found"))
        }
        val json = response.extract().body().jsonPath()
        val correlationId = json.getString("correlationId")
        assertThat(json.getString("instance")).isEqualTo("urn:openbank:error-occurrence:$correlationId")
        assertThat(json.getString("traceId")).isEqualTo(correlationId)
    }

    @Test
    @TestSecurity(user = "error-it", roles = ["ROLE_ADMIN"])
    fun `blacklisting a missing TPP uses the migrated not found contract`() {
        val tppId = "CZ-CNB-MISSING-${UUID.randomUUID().toString().take(8)}"

        Given {
            contentType("application/json")
            body("""{"reason":"licence revoked"}""")
        } When {
            post("/api/v1/tpp-registry/$tppId/blacklist")
        } Then {
            statusCode(404)
            contentType("application/json")
            body("error", equalTo("NOT_FOUND"))
            body("message", equalTo("TPP $tppId not found"))
            body("code", equalTo("TPP_NOT_FOUND"))
            body("type", equalTo("urn:openbank:error:tpp-not-found"))
            body("detail", equalTo("TPP $tppId not found"))
        }
    }
}
