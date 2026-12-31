// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.ClaimType
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Real-Postgres proof for the lifecycle approval execution boundary.
 *
 * Request-key replay and terminal rejection are serialised in Postgres across callers. Approval
 * Approval execution changes the grant, stamps exactly one lifecycle event and records EXECUTED in
 * one transaction. Legacy proposal rows without an observed revision remain fail-closed.
 */
@QuarkusTest
@TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = "checker"),
        Claim(key = "preferred_username", value = "checker"),
        Claim(key = "person_id", value = "staff-checker"),
        Claim(key = "amr", value = "[\"pwd\",\"otp\"]", type = ClaimType.JSON_ARRAY),
    ],
)
@QuarkusTestResource(DelegationLifecycleApprovalConcurrencyIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class DelegationLifecycleApprovalConcurrencyIT {
    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> = InMemoryConnector.switchOutgoingChannelsToInMemory(
            "delegation-events-out",
            "approval-group-revisions-out",
        )

        override fun stop() = InMemoryConnector.clear()
    }

    @Test
    fun `an admitted human checker can inspect and bind a lifecycle decision to the exact reviewed proposal`() {
        val gate = RestAssured.given().get("/api/v1/delegations/approvals/capabilities")
        assertThat(gate.statusCode).isEqualTo(HTTP_OK)
        assertThat(gate.jsonPath().getBoolean("mutationsEnabled")).isTrue()
        assertThat(gate.jsonPath().getBoolean("reviewedDecision")).isTrue()
        val seeded = seedApproval("maker")
        val url = "/api/v1/delegations/approvals/${seeded.approvalId}/decision"

        fun vote(maker: String, revision: Long) = RestAssured.given()
            .contentType(ContentType.JSON)
            .body(
                """
                {"approve":true,"reason":"checked",
                 "reviewed":{"proposedBy":"$maker","expectedLifecycleRevision":$revision}}
                """.trimIndent(),
            )
            .post(url)
        val unbound = RestAssured.given().contentType(ContentType.JSON)
            .body("""{"approve":true,"reason":"checked"}""").post(url)
        assertThat(unbound.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(vote("different", 0).statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(vote("maker", 1).statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(text("select state from delegation_lifecycle_approvals where id = ?", seeded.approvalId))
            .isEqualTo("PROPOSED")
        val accepted = vote("maker", 0)
        assertThat(accepted.statusCode).isEqualTo(HTTP_OK)
        assertThat(accepted.jsonPath().getBoolean("makerVerified")).isTrue()
        assertThat(accepted.body.asString()).doesNotContain("staff-checker", "staff-maker")
        assertThat(accepted.jsonPath().getString("decidedBy")).isEqualTo("checker")
        assertThat(accepted.jsonPath().getString("state")).isEqualTo("EXECUTED")
        assertThat(vote("maker", 1).statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(vote("maker", 0).statusCode).isEqualTo(HTTP_OK)
        assertThat(scalar("select count(*) from delegation_outbox where aggregate_id = ?", seeded.grantId)).isEqualTo(1)
    }

    @Test
    fun `concurrent proposal retries create one durable row`() {
        val grantId = seedGrant()
        val requestKey = "it-${UUID.randomUUID()}"

        val statuses = race(
            { propose(grantId, requestKey) },
            { propose(grantId, requestKey) },
        )

        assertThat(statuses).containsExactlyInAnyOrder(HTTP_CREATED, HTTP_CREATED)
        assertThat(countByRequestKey(requestKey)).isEqualTo(1)
    }

    @Test
    fun `identical concurrent rejections keep one immutable terminal decision`() {
        val seeded = seedApproval("maker")

        val statuses = race(
            { decide(seeded.approvalId, approve = false, reason = "evidence insufficient") },
            { decide(seeded.approvalId, approve = false, reason = "evidence insufficient") },
        )

        assertThat(statuses).containsExactlyInAnyOrder(HTTP_OK, HTTP_OK)
        assertThat(text("select state from delegation_lifecycle_approvals where id = ?", seeded.approvalId))
            .isEqualTo("REJECTED")
        assertThat(text("select status from delegation_grants where id = ?", seeded.grantId))
            .isEqualTo("ACTIVE")
        assertThat(scalar("select count(*) from delegation_outbox where aggregate_id = ?", seeded.grantId))
            .isZero()
    }

    @Test
    fun `approval execution atomically changes grant records evidence and writes one outbox event`() {
        val seeded = seedApproval("maker")

        assertThat(decide(seeded.approvalId, approve = true, reason = "evidence checked"))
            .isEqualTo(HTTP_OK)
        assertThat(text("select state from delegation_lifecycle_approvals where id = ?", seeded.approvalId))
            .isEqualTo("EXECUTED")
        assertThat(text("select status from delegation_grants where id = ?", seeded.grantId))
            .isEqualTo("SUSPENDED")
        assertThat(scalar("select count(*) from delegation_outbox where aggregate_id = ?", seeded.grantId))
            .isEqualTo(1)
    }

    @Test
    fun `maker cannot reject their own proposal`() {
        val seeded = seedApproval("checker")

        assertThat(decide(seeded.approvalId, approve = false, reason = "self decision"))
            .isEqualTo(HTTP_FORBIDDEN)
        assertThat(text("select state from delegation_lifecycle_approvals where id = ?", seeded.approvalId))
            .isEqualTo("PROPOSED")
    }

    @Test
    fun `another account of the checker cannot supply an independent decision`() {
        val seeded = seedApproval("checker-alias", "staff-checker")
        assertThat(decide(seeded.approvalId, approve = true, reason = "reviewed")).isEqualTo(HTTP_FORBIDDEN)
        assertThat(text("select state from delegation_lifecycle_approvals where id = ?", seeded.approvalId))
            .isEqualTo("PROPOSED")
    }

    private fun seedApproval(maker: String, person: String = "staff-maker"): Seeded {
        val grantId = seedGrant()
        val approvalId = UUID.randomUUID()
        jdbc().use { connection ->
            connection.prepareStatement(
                """
                insert into delegation_lifecycle_approvals
                    (id, delegation_id, operation, requested_reason, request_key,
                     proposed_by, maker_person, proposed_at, expected_lifecycle_revision, state)
                values (?, ?, 'SUSPEND', 'fraud signal reviewed', ?, ?, ?, now(), 0, 'PROPOSED')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, approvalId)
                statement.setObject(2, grantId)
                statement.setString(3, "it-$approvalId")
                statement.setString(4, maker)
                statement.setString(5, person)
                statement.executeUpdate()
            }
        }
        return Seeded(grantId, approvalId)
    }

    private fun seedGrant(): UUID {
        val grantId = UUID.randomUUID()
        jdbc().use { connection ->
            connection.prepareStatement(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id,
                     approval_policy, valid_from, status, created_at, updated_at)
                values (?, ?, ?, 'ACCOUNT', ?, 'SOLO', now() - interval '1 day',
                        'ACTIVE', now() - interval '1 day', now() - interval '1 day')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, grantId)
                statement.setObject(2, UUID.randomUUID())
                statement.setObject(3, UUID.randomUUID())
                statement.setObject(4, UUID.randomUUID())
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "insert into delegation_capabilities (grant_id, capability) " +
                    "values (?, 'ACCOUNT_READ_BALANCES')",
            ).use { statement ->
                statement.setObject(1, grantId)
                statement.executeUpdate()
            }
        }
        return grantId
    }

    private fun propose(grantId: UUID, requestKey: String): Int = RestAssured.given()
        .contentType(ContentType.JSON)
        .header("X-Request-ID", requestKey)
        .body(
            """{"delegationId":"$grantId","operation":"SUSPEND","reason":"fraud signal reviewed"}""",
        )
        .post("/api/v1/delegations/approvals")
        .statusCode

    private fun decide(approvalId: UUID, approve: Boolean, reason: String): Int = RestAssured.given()
        .contentType(ContentType.JSON)
        .body(
            """
            {"approve":$approve,"reason":"$reason",
             "reviewed":{"proposedBy":"maker","expectedLifecycleRevision":0}}
            """.trimIndent(),
        )
        .post("/api/v1/delegations/approvals/$approvalId/decision")
        .statusCode

    private fun race(first: () -> Int, second: () -> Int): List<Int> {
        val barrier = CyclicBarrier(CONCURRENT_CALLERS)
        val pool = Executors.newFixedThreadPool(CONCURRENT_CALLERS)
        return try {
            listOf(first, second).map { call ->
                pool.submit<Int> {
                    barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    call()
                }
            }.map { it.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun countByRequestKey(requestKey: String): Int = jdbc().use { connection ->
        connection.prepareStatement(
            "select count(*) from delegation_lifecycle_approvals where request_key = ?",
        ).use { statement ->
            statement.setString(1, requestKey)
            statement.executeQuery().use { result ->
                result.next()
                result.getInt(1)
            }
        }
    }

    private fun scalar(sql: String, id: UUID): Int = jdbc().use { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { result ->
                result.next()
                result.getInt(1)
            }
        }
    }

    private fun text(sql: String, id: UUID): String = jdbc().use { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { result ->
                result.next()
                result.getString(1)
            }
        }
    }

    private fun jdbc(): Connection {
        val url = ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java)
        return DriverManager.getConnection(url, "openbank", "openbank_secret")
    }

    private data class Seeded(val grantId: UUID, val approvalId: UUID)

    private companion object {
        const val CONCURRENT_CALLERS = 2
        const val BARRIER_TIMEOUT_SECONDS = 10L
        const val CALL_TIMEOUT_SECONDS = 60L
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
    }
}
