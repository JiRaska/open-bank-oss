// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.statement.e2e.UpstreamServicesStubResource
import io.quarkus.scheduler.Scheduler
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.config
import io.restassured.RestAssured.given
import io.restassured.config.HttpClientConfig.httpClientConfig
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * Runs the actual scheduler and reactive close engine against PostgreSQL. Only the accounting
 * clock and upstream HTTP services are controlled, and the registry fixture is seeded directly.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(UpstreamServicesStubResource::class)
@QuarkusTestResource(PeriodCloseSchedulerVertxContextIT.InMemoryKafkaResource::class)
@TestProfile(PeriodCloseCatchUpOrderingIT.FastSchedulerProfile::class)
class PeriodCloseCatchUpOrderingIT {

    @Inject
    lateinit var postgres: Pool

    @Inject
    lateinit var scheduler: Scheduler

    @Inject
    lateinit var accountingClock: Clock

    @AfterEach
    fun pauseScheduler() {
        scheduler.pause()
    }

    class FastSchedulerProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.statement.close-cron" to "*/2 * * * * ?",
            "openbank.statement.scheduled-close.enabled" to "true",
            "openbank.outbox.dispatch-enabled" to "false",
            "authz.enforce" to "false",
            "quarkus.oidc-client.enabled" to "false",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(MarchClock::class.java)
    }

    @Alternative
    @ApplicationScoped
    class MarchClock : Clock() {
        private val started = System.nanoTime()

        override fun getZone(): ZoneId = ZoneId.of("Europe/Prague")

        override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)

        override fun instant(): Instant = Instant.parse("2026-03-01T01:30:00Z")
            .plusNanos(System.nanoTime() - started)
    }

    @Test
    @TestSecurity(user = "e2e-statement-scheduler-operator", roles = ["ROLE_OPERATOR", "ROLE_VIEWER"])
    fun `scheduled close waits for the earliest failed month then closes both in order`() {
        scheduler.pause()
        assertThat(closeExactMonth("2025-12-01", "2025-12-31").getInt("[0].legalSequenceNumber")).isEqualTo(1)
        postgres.preparedQuery(
            "INSERT INTO account_registry (account_id, party_id, currency, registered_at) " +
                "VALUES ($1, $2, 'CZK', now())",
        ).execute(Tuple.of(ACCOUNT, UpstreamServicesStubResource.PARTY_ID))
            .await().atMost(Duration.ofSeconds(10))
        val firstNotBefore = accountingClock.instant()
        scheduler.resume()
        val first = awaitCloseRun(firstNotBefore, "COMPLETED_WITH_FAILURES")
        scheduler.pause()
        assertThat(first["pocketsClosed"]).isEqualTo(0)
        assertThat(first["pocketsFailed"]).isEqualTo(1)
        assertThat(first["pocketsSkipped"]).isEqualTo(0)
        given().get("/api/v1/statements/close-runs/${first["id"]}/failures").then()
            .statusCode(200)
            .body("size()", equalTo(1))
            .body("[0].accountId", equalTo(ACCOUNT.toString()))
            .body("[0].periodFrom", equalTo("2026-01-01"))
            .body("[0].reason", equalTo("RECONCILIATION"))
        assertThat(periodEnds()).containsExactly("2025-12-31")

        UpstreamServicesStubResource.repairStrandedBalance()
        val retryNotBefore = accountingClock.instant()
        scheduler.resume()
        val retry = awaitCloseRun(retryNotBefore, "COMPLETED")
        scheduler.pause()
        assertThat(retry["pocketsClosed"]).isEqualTo(2)
        assertThat(retry["pocketsFailed"]).isEqualTo(0)
        assertThat(retry["pocketsSkipped"]).isEqualTo(0)
        val statements = given().get("/api/v1/statements/$ACCOUNT").then().statusCode(200).extract().jsonPath()
        val periodsBySequence = statements.getList<Map<String, Any?>>("")
            .associate { it["legalSequenceNumber"] to it["periodTo"] }
        assertThat(periodsBySequence).containsExactlyInAnyOrderEntriesOf(
            mapOf(1 to "2025-12-31", 2 to "2026-01-31", 3 to "2026-02-28"),
        )
    }

    private fun closeExactMonth(from: String, to: String) = given()
        .contentType("application/json")
        .queryParam("from", from)
        .queryParam("to", to)
        .post("/api/v1/statements/$ACCOUNT/close").then().statusCode(200).extract().jsonPath()

    private fun periodEnds(): List<String> = given().get("/api/v1/statements/$ACCOUNT").then()
        .statusCode(200).extract().jsonPath().getList("periodTo")

    private fun awaitCloseRun(notBefore: Instant, status: String): Map<String, Any?> {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (System.nanoTime() < deadline) {
            val runs = given().config(
                config().httpClient(
                    httpClientConfig()
                        .setParam("http.connection.timeout", 5000)
                        .setParam("http.socket.timeout", 5000),
                ),
            ).get("/api/v1/statements/close-runs").then()
                .statusCode(200).extract().jsonPath().getList<Map<String, Any?>>("")
            runs.firstOrNull {
                it["trigger"] == "SCHEDULED" &&
                    it["status"] == status &&
                    it["accountsEnumerated"] == 1 &&
                    !OffsetDateTime.parse(it["startedAt"].toString()).toInstant().isBefore(notBefore)
            }?.let { return it }
            Thread.sleep(250)
        }
        error("The scheduled close never produced the expected durable run status: $status")
    }

    private companion object {
        val ACCOUNT: UUID = UUID.fromString("9639ab2a-0cf6-4bfc-a76b-578526fd88bf")
    }
}
