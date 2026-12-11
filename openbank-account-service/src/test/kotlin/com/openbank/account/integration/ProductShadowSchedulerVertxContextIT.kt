// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * Proves the onOpen product-IR shadow actually RUNS when the scheduler dispatches it (ADR-0352 §9).
 *
 * The shadow is off in the `%test` profile, so nothing else exercises its real `@Scheduled` path. A
 * non-`suspend` tick has no Vert.x context, and a `runBlocking` body around the reactive repositories
 * fails before the first query (#2148, #2187); calling `runOnce()` from a test would supply the very
 * context the scheduler does not. This profile turns the shadow on with a two-second cadence, and the
 * test waits for a scheduler-dispatched tick to drain a queued row it seeded.
 */
@QuarkusTest
@TestProfile(ProductShadowSchedulerVertxContextIT.FastShadowProfile::class)
class ProductShadowSchedulerVertxContextIT {

    /** Literals only: a `QuarkusTestProfile` loads in a different classloader from the test class. */
    class FastShadowProfile : QuarkusTestProfile {
        // Own boot with only the shared Postgres+Redpanda resource: global resources from other ITs
        // (extra brokers, fixed-port stubs) must not start in, or reorder, this profile's boot.
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_it"),
            ),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.account.product-shadow.enabled" to "true",
            "openbank.account.product-shadow.every" to "2s",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    private fun connection(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun status(id: UUID): Pair<String?, String?> = connection().use { c ->
        val st = c.prepareStatement("SELECT status, outcome FROM account_product_shadow_input WHERE id = ?::uuid")
        st.setString(1, id.toString())
        val rs = st.executeQuery()
        val row = if (rs.next()) rs.getString(1) to rs.getString(2) else null to null
        st.close()
        row
    }

    @Test
    fun `a scheduler-dispatched tick drains a queued shadow input`() {
        // An input for an account that does not exist: the tick must complete it as SOURCE_MISSING.
        val id = UUID.randomUUID()
        connection().use { c ->
            c.prepareStatement(
                "INSERT INTO account_product_shadow_input " +
                    "(id, account_id, status, attempts, next_attempt_at, created_at) " +
                    "VALUES (?::uuid, ?::uuid, 'PENDING', 0, now() - interval '1 minute', now() - interval '1 minute')",
            ).use { st ->
                st.setString(1, id.toString())
                st.setString(2, UUID.randomUUID().toString())
                st.executeUpdate()
            }
        }

        val deadline = System.nanoTime() + BUDGET_NANOS
        var seen = status(id)
        while (seen.first != "DONE" && System.nanoTime() < deadline) {
            Thread.sleep(POLL_INTERVAL_MILLIS)
            seen = status(id)
        }

        assertThat(seen)
            .describedAs(
                "a scheduler-dispatched shadow tick must drain the queue; a row still PENDING means the " +
                    "tick threw off the Vert.x context before its first query (#2148/#2187)",
            )
            .isEqualTo("DONE" to "SOURCE_MISSING")
    }

    private companion object {
        /** Generous vs the 2 s cadence so a slow CI runner cannot flake the wait. */
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_INTERVAL_MILLIS = 250L
    }
}
