// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.integration

import com.openbank.consent.application.port.out.ScaChallengeSnapshot
import com.openbank.consent.infrastructure.client.ResilientScaChallengeClient
import com.openbank.consent.it.ConsentPostgresRedisTestResource
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** The consent state machine against real Postgres: what is stored decides, not what was read. */
@QuarkusTest
@QuarkusTestResource(ConsentPostgresRedisTestResource::class)
@TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
class ConsentStateMachineIT {

    @Inject
    lateinit var dataSource: DataSource

    private val party = UUID.randomUUID()

    /** Runs after the activation has read the consent and before it writes. */
    @Volatile
    private var beforeWrite: () -> Unit = {}

    @BeforeEach
    fun scaChallengeCompletes() {
        beforeWrite = {}
        val client = mockk<ResilientScaChallengeClient>()
        coEvery { client.getChallenge(any()) } answers {
            beforeWrite()
            ScaChallengeSnapshot(firstArg(), party, "CONSENT_GRANT", "COMPLETED")
        }
        QuarkusMock.installMockForType(client, ResilientScaChallengeClient::class.java)
    }

    @Test
    fun `a revocation that commits during an activation stands`() {
        val id = create()
        beforeWrite = { sql("UPDATE consents SET status = 'REVOKED' WHERE id = ?", id) }

        assertThat(activate(id, UUID.randomUUID())).isEqualTo(409)

        assertThat(status(id)).isEqualTo("REVOKED")
        assertThat(events(id)).doesNotContain("ConsentGranted")
    }

    @Test
    fun `an activation that waits for an uncommitted revocation sees it`() {
        val id = create()
        dataSource.connection.use { revoking ->
            revoking.autoCommit = false
            beforeWrite = {
                revoking.prepareStatement("UPDATE consents SET status = 'REVOKED' WHERE id = ?").use {
                    it.setObject(1, id)
                    it.executeUpdate()
                }
                Thread {
                    Thread.sleep(HOLD_LOCK_MS)
                    revoking.commit()
                }.start()
            }

            assertThat(activate(id, UUID.randomUUID())).isEqualTo(409)
        }

        assertThat(status(id)).isEqualTo("REVOKED")
        assertThat(events(id)).doesNotContain("ConsentGranted")
    }

    @Test
    fun `a replaced consent stays replaced and its replacement stays active`() {
        val challenge = UUID.randomUUID()
        val old = create()
        assertThat(activate(old, challenge)).isEqualTo(200)
        val replacement = create()
        assertThat(activate(replacement, UUID.randomUUID())).isEqualTo(200)
        assertThat(status(old)).isEqualTo("SUPERSEDED")

        assertThat(activate(old, challenge)).isEqualTo(409)

        assertThat(status(old)).isEqualTo("SUPERSEDED")
        assertThat(status(replacement)).isEqualTo("ACTIVE")
    }

    @Test
    fun `an older consent revoked during the activation that replaces it stays revoked`() {
        val old = create()
        assertThat(activate(old, UUID.randomUUID())).isEqualTo(200)
        val replacement = create()
        dataSource.connection.use { revoking ->
            revoking.autoCommit = false
            beforeWrite = {
                revoking.prepareStatement("UPDATE consents SET status = 'REVOKED' WHERE id = ?").use {
                    it.setObject(1, old)
                    it.executeUpdate()
                }
                Thread {
                    Thread.sleep(HOLD_LOCK_MS)
                    revoking.commit()
                }.start()
            }

            assertThat(activate(replacement, UUID.randomUUID())).isEqualTo(200)
        }

        assertThat(status(old)).isEqualTo("REVOKED")
        assertThat(events(old)).doesNotContain("ConsentSuperseded")
        assertThat(status(replacement)).isEqualTo("ACTIVE")
    }

    @Test
    fun `repeating a successful activation answers the same and publishes once`() {
        val id = create()
        val challenge = UUID.randomUUID()

        assertThat(activate(id, challenge)).isEqualTo(200)
        assertThat(activate(id, challenge)).isEqualTo(200)
        assertThat(activate(id, UUID.randomUUID())).isEqualTo(409)

        assertThat(events(id).filter { it == "ConsentGranted" }).hasSize(1)
    }

    @Test
    fun `an active consent is not rejected`() {
        val id = create()
        assertThat(activate(id, UUID.randomUUID())).isEqualTo(200)

        given().contentType("application/json").queryParam("reason", "declined")
            .post("/api/v1/consents/$id/reject").then().statusCode(409)

        assertThat(status(id)).isEqualTo("ACTIVE")
        assertThat(events(id)).doesNotContain("ConsentRejected")
    }

    private fun create(): UUID = UUID.fromString(
        given().contentType("application/json").body(
            """
            {"partyId":"$party","granteeId":"tpp-state-it","granteeType":"TPP","granteeName":"IT TPP",
            "scopes":["ACCOUNTS_READ"],"accountIbans":["CZ6508000000192000145399"],
            "validTo":"${OffsetDateTime.now().plusDays(30)}"}
            """.trimIndent(),
        ).post("/api/v1/consents").then().statusCode(201).extract().path<String>("id"),
    )

    private fun activate(id: UUID, challenge: UUID): Int = given().contentType("application/json")
        .queryParam("scaSessionId", challenge.toString())
        .post("/api/v1/consents/$id/activate").statusCode()

    private fun status(id: UUID): String = strings("SELECT status FROM consents WHERE id = ?", id).single()

    private fun events(id: UUID) = strings("SELECT event_type FROM consent_outbox WHERE aggregate_id = ?", id)

    private fun sql(statement: String, id: UUID) {
        dataSource.connection.use { connection ->
            val prepared = connection.prepareStatement(statement)
            prepared.setObject(1, id)
            prepared.executeUpdate()
        }
    }

    private fun strings(query: String, id: UUID): List<String> = dataSource.connection.use { connection ->
        val prepared = connection.prepareStatement(query)
        prepared.setObject(1, id)
        val rows = prepared.executeQuery()
        buildList { while (rows.next()) add(rows.getString(1)) }
    }

    private companion object {
        const val HOLD_LOCK_MS = 500L
    }
}
