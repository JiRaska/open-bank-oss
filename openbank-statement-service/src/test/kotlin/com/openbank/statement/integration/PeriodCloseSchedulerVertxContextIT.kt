// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.statement.e2e.StatementPeriodCloseJourneyE2E.Companion.BROKEN_ACCOUNT
import com.openbank.statement.e2e.StatementPeriodCloseJourneyE2E.Companion.MAIN_ACCOUNT
import com.openbank.statement.e2e.UpstreamServicesStubResource
import io.quarkus.scheduler.Scheduler
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.config
import io.restassured.RestAssured.given
import io.restassured.config.HttpClientConfig.httpClientConfig
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * Runs the actual scheduler and reactive close engine against PostgreSQL. Only the accounting
 * clock and upstream HTTP services are controlled, and the registry fixture is seeded directly.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(UpstreamServicesStubResource::class)
@QuarkusTestResource(PeriodCloseSchedulerVertxContextIT.InMemoryKafkaResource::class)
@TestProfile(PeriodCloseSchedulerVertxContextIT.FastSchedulerProfile::class)
class PeriodCloseSchedulerVertxContextIT {

    @Inject
    lateinit var postgres: Pool

    @Inject
    lateinit var scheduler: Scheduler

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

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(FebruaryClock::class.java)
    }

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchIncomingChannelsToInMemory("account-events-in") +
                InMemoryConnector.switchOutgoingChannelsToInMemory("statement-events-out")

        override fun stop() = InMemoryConnector.clear()
    }

    @Alternative
    @ApplicationScoped
    class FebruaryClock : Clock() {
        private val started = System.nanoTime()

        override fun getZone(): ZoneId = ZoneId.of("Europe/Prague")

        override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)

        override fun instant(): Instant = Instant.parse("2026-02-01T01:30:00Z")
            .plusNanos(System.nanoTime() - started)
    }

    @Test
    @TestSecurity(user = "e2e-statement-scheduler-viewer", roles = ["ROLE_VIEWER"])
    fun `the real scheduler commits a reconciled January close and isolates a broken pocket`() {
        UpstreamServicesStubResource.wireAccount(MAIN_ACCOUNT)
        postgres.preparedQuery(
            "INSERT INTO account_registry (account_id, party_id, currency, registered_at) " +
                "VALUES ($1, $3, 'CZK', now()), ($2, $3, 'CZK', now())",
        ).execute(Tuple.of(MAIN_ACCOUNT, BROKEN_ACCOUNT, UpstreamServicesStubResource.PARTY_ID))
            .await().atMost(Duration.ofSeconds(10))

        val run = awaitCloseRun()
        assertThat(run["trigger"]).isEqualTo("SCHEDULED")
        assertThat(run["status"]).isEqualTo("COMPLETED_WITH_FAILURES")
        assertThat(run["periodFrom"]).isEqualTo("2026-01-01")
        assertThat(run["periodTo"]).isEqualTo("2026-01-31")
        assertThat(run["accountsEnumerated"]).isEqualTo(2)
        assertThat(run["pocketsClosed"]).isEqualTo(1)
        assertThat(run["pocketsFailed"]).isEqualTo(1)

        given().get("/api/v1/statements/close-runs/${run["id"]}/failures").then()
            .statusCode(200)
            .body("size()", equalTo(1))
            .body("[0].accountId", equalTo(BROKEN_ACCOUNT.toString()))
            .body("[0].reason", equalTo("RECONCILIATION"))
        val summary = given().get("/api/v1/statements/$MAIN_ACCOUNT/CZK/1/summary").then()
            .statusCode(200)
            .body("periodTo", equalTo("2026-01-31"))
            .body("entries", hasSize<Any>(2))
            .extract().jsonPath()
        assertThat(BigDecimal(summary.getString("openingBalance.amount"))).isEqualByComparingTo("1000.00")
        assertThat(BigDecimal(summary.getString("closingBalance.amount"))).isEqualByComparingTo("1075.00")
        given().get("/api/v1/statements/$BROKEN_ACCOUNT").then()
            .statusCode(200)
            .body("size()", equalTo(0))
    }

    private fun awaitCloseRun(): Map<String, Any?> {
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
            runs.firstOrNull { it["pocketsClosed"] == 1 }?.let { return it }
            Thread.sleep(250)
        }
        error("The scheduled close never persisted a successful pocket")
    }
}
