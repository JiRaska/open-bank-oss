// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.CatalogProduct
import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
import com.openbank.account.application.port.out.ProductCatalogPort
import com.openbank.account.application.port.out.ProductLookupResult
import com.openbank.account.application.port.out.PublishedRevision
import com.openbank.account.application.port.out.RevisionResolution
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.shadow.ShadowFixtures
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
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
            "openbank.account.product-shadow.verification.mode" to "hmac",
            "openbank.account.product-shadow.verification.hmac-secret" to ShadowFixtures.SECRET,
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(SignedOpeningCatalog::class.java)
    }

    @Alternative
    @ApplicationScoped
    class SignedOpeningCatalog :
        ProductCatalogPort,
        CatalogRevisionIrPort {
        override suspend fun findById(productId: UUID): ProductLookupResult = ProductLookupResult.Found(
            CatalogProduct(productId, "CURRENT-ACCOUNT", "ACTIVE", "EUR"),
        )

        override suspend fun resolvePublishedRevision(productId: UUID, effectiveAt: Instant): RevisionResolution =
            RevisionResolution.Published(
                PublishedRevision(
                    revisionId = if (productId == TAMPERED_PRODUCT_ID) TAMPERED_REVISION_ID else REVISION_ID,
                    offeringId = productId,
                    number = 1,
                    contentHash = ShadowFixtures.CONTENT_HASH,
                    irRevisionHash = ShadowFixtures.parse().revisionHash,
                    irVersion = 1,
                ),
            )

        override suspend fun fetch(revisionId: String): StoredRevisionIr = when (revisionId) {
            REVISION_ID.toString() -> ShadowFixtures.signed(revisionId)
            TAMPERED_REVISION_ID.toString() -> {
                val signed = ShadowFixtures.signed(revisionId)
                signed.copy(signature = checkNotNull(signed.signature).copy(signature = "AAAA"))
            }
            else -> throw CatalogRevisionNotFoundException("synthetic revision not found")
        }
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

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `a real opening is compared by the scheduler against its verified signed revision`() {
        val accountId = openAccount(UUID.randomUUID())
        assertThat(awaitOpeningOutcome(accountId)).isEqualTo("AGREED")
        connection().use { c ->
            c.prepareStatement(
                """
                SELECT a.product_revision_id, ir.revision_hash, ir.signature
                FROM accounts a JOIN account_product_revision_ir ir ON ir.revision_id = a.product_revision_id
                WHERE a.id = ?::uuid
                """.trimIndent(),
            ).use { st ->
                st.setString(1, accountId)
                st.executeQuery().use { rs ->
                    assertThat(rs.next()).isTrue()
                    val fixture = ShadowFixtures.signed(REVISION_ID.toString())
                    assertThat(rs.getObject(1)).isEqualTo(REVISION_ID)
                    assertThat(rs.getString(2)).isEqualTo(fixture.revisionHash)
                    assertThat(rs.getString(3)).isEqualTo(fixture.signature?.signature)
                }
            }
        }
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `a real opening with a tampered signature is never compared or cached`() {
        val accountId = openAccount(TAMPERED_PRODUCT_ID)

        assertThat(awaitOpeningOutcome(accountId)).isEqualTo("VERIFICATION_FAILED")
        connection().use { c ->
            c.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM account_product_revision_ir WHERE revision_id = ?)",
            ).use { st ->
                st.setObject(1, TAMPERED_REVISION_ID)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    assertThat(rs.getBoolean(1)).isFalse()
                }
            }
        }
    }

    private fun openAccount(product: UUID): String {
        val party = UUID.randomUUID()
        return given().contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString())
            .body(
                """{"partyId":"$party","productId":"$product","accountType":"CURRENT","currencyCode":"EUR",
                    "legalName":"Synthetic opening shadow"}""",
            )
            .post("/api/v1/accounts").then().statusCode(201).extract().path<String>("id")
    }

    private fun awaitOpeningOutcome(accountId: String): String? {
        val deadline = System.nanoTime() + BUDGET_NANOS
        var outcome = openingOutcome(accountId)
        while (outcome == null && System.nanoTime() < deadline) {
            Thread.sleep(POLL_INTERVAL_MILLIS)
            outcome = openingOutcome(accountId)
        }

        return outcome
    }

    private fun openingOutcome(accountId: String): String? = connection().use { c ->
        c.prepareStatement(
            "SELECT (SELECT outcome FROM account_product_shadow_input WHERE account_id = ?::uuid AND status = 'DONE')",
        ).use { st ->
            st.setString(1, accountId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getString(1)
            }
        }
    }

    private companion object {
        val REVISION_ID: UUID = UUID.fromString("00000000-2222-4000-8000-000000000123")

        val TAMPERED_PRODUCT_ID: UUID = UUID.fromString("00000000-2222-4000-8000-000000000124")
        val TAMPERED_REVISION_ID: UUID = UUID.fromString("00000000-2222-4000-8000-000000000125")

        /** Generous vs the 2 s cadence so a slow CI runner cannot flake the wait. */
        const val BUDGET_NANOS = 60_000_000_000L
        const val POLL_INTERVAL_MILLIS = 250L
    }
}
