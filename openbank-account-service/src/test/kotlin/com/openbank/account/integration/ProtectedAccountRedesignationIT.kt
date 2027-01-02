// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.config.HttpClientConfig
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * o.s.ř. §304c(4) re-designation and the work list, through real HTTP with rows and outbox read
 * by plain JDBC. The profile also runs the REAL deadline sweep on a two-second cron, so the
 * escalation test exercises the scheduler's own Vert.x-less thread, not a direct call that would
 * supply a context the scheduler does not have.
 */
@QuarkusTest
@TestProfile(ProtectedAccountRedesignationIT.Profile::class)
class ProtectedAccountRedesignationIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.require-verified-notice" to "true",
            "quarkus.scheduler.enabled" to "true",
            "openbank.protected-account.deadline-sweep-cron" to "*/2 * * * * ?",
            "openbank.outbox.dispatch-enabled" to "false",
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> =
            mutableSetOf(StubPartyDirectory::class.java, VerifiedCourtNotice::class.java)

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_protected_redesignation_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var registry: MeterRegistry

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    @Test
    @TestSecurity(user = "legal-rd", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd"),
            Claim(key = "sub", value = "legal-rd"),
        ],
    )
    fun `a call stored without its caller's subject is repeated, and the deadline stays`() {
        val (id, _) = seedEstablished(UUID.randomUUID())
        fun stored(column: String) = db.query("SELECT $column FROM protected_account_requests WHERE id = ?", id)
        fun call(letter: String) = json().body(mapOf("letterReference" to letter, "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then()
        call("LTR-1").statusCode(200)
        // The username alone changes, as an older replica (or a rename between two cycles) leaves it.
        db.sql("UPDATE protected_account_requests SET redesignation_requested_by = 'legal-former' WHERE id = ?", id)
        assertThat(stored("redesignation_requested_by_sub")).isNull()
        val due = stored("redesignation_due_by")

        call("LTR-2").statusCode(422)
        call("LTR-1").statusCode(200)

        assertThat(stored("redesignation_requested_by_sub")).isEqualTo("legal-rd")
        assertThat(stored("redesignation_requested_by")).isEqualTo("legal-rd")
        assertThat(stored("redesignation_superseded_requested_by")).isEqualTo("legal-former")
        assertThat(stored("redesignation_due_by")).isEqualTo(due)
        call("LTR-1").statusCode(422)
    }

    @Test
    @TestSecurity(user = "legal-rd", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd"),
            Claim(key = "sub", value = "legal-rd"),
        ],
    )
    fun `call, designate, confirm by a different identity switches the enforced account`() {
        val party = UUID.randomUUID()
        val (id, oldSource) = seedEstablished(party)
        val newSource = db.seedAccount(party)

        json().body(mapOf("letterReference" to "LTR-1", "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then().statusCode(200).extract().jsonPath().also {
                assertThat(it.getString("redesignation.status")).isEqualTo("REQUESTED")
                assertThat(it.getString("redesignation.dueBy")).isEqualTo(today.plusDays(14).toString())
                assertThat(it.getString("redesignation.deadlineBasis")).contains("source=config")
            }
        // A second open call is refused.
        json().body(mapOf("letterReference" to "LTR-2", "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then().statusCode(422)

        val designation = json().body(mapOf("accountId" to newSource, "documentReference" to "SIGNED-1"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(200).extract().jsonPath()
        assertThat(designation.getString("redesignation.status")).isEqualTo("DESIGNATED")
        val version = designation.getLong("redesignation.reviewVersion")

        // maker == checker: the same identity recorded the designation (and issued the call).
        confirmation(version).post("$PATH/$id/redesignation/confirm").then().statusCode(403)
        // An older replica writes the username alone: the previous person's subject is dropped with it.
        db.sql("UPDATE protected_account_requests SET redesignation_designated_by = 'intake-y' WHERE id = ?", id)
        assertThat(db.query("SELECT redesignation_designated_by_sub FROM protected_account_requests WHERE id = ?", id))
            .isNull()
        takenBy(id, "redesignation_designated_by", "intake-z")
        confirmation(version).post("$PATH/$id/redesignation/confirm").then().statusCode(403) // still the caller
        assertThat(db.query("SELECT debtor_enforced_account_id FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo(oldSource.toString())

        db.sql(
            "UPDATE protected_account_requests SET redesignation_requested_by = 'officer-z', " +
                "redesignation_requested_by_sub = 'officer-z' WHERE id = ?",
            id,
        )
        val done = confirmation(version).post("$PATH/$id/redesignation/confirm")
            .then().statusCode(200).extract().jsonPath()
        assertThat(done.getString("enforcedAccountId")).isEqualTo(newSource.toString())
        assertThat(done.getString("redesignation.status")).isEqualTo("COMPLETED")
        assertThat(done.getString("redesignation.previousEnforcedAccountId")).isEqualTo(oldSource.toString())
        assertThat(done.getString("redesignation.confirmedBy")).isEqualTo("legal-rd")
        assertThat(db.outboxTypes(id)).containsExactlyInAnyOrder(
            "ProtectedAccountRedesignationRequested",
            "ProtectedAccountDesignationRecorded",
            "ProtectedAccountEnforcedAccountRedesignated",
        )
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @TestSecurity(user = "legal-rd-race", roles = [INTAKE, OFFICER, APPROVER, OPERATOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd-race"),
            Claim(key = "sub", value = "00000000-0000-0000-0000-000000000099"),
        ],
    )
    fun `confirmation revalidates the designated account under its row lock`() {
        val seed = seedDesignationForConfirmation(UUID.randomUUID())
        val (id, oldSource) = seed.established
        dataSource.connection.use { requestLock ->
            requestLock.autoCommit = false
            requestLock.prepareStatement("SELECT id FROM protected_account_requests WHERE id = ? FOR UPDATE").use {
                it.setObject(1, id)
                it.executeQuery().use { rs -> assertThat(rs.next()).isTrue() }
            }
            val blockerPid = requestLock.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_backend_pid()").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
            Executors.newSingleThreadExecutor().use { executor ->
                // A dedicated thread inherits Quarkus' test classloader; the common pool does not.
                val confirmation = CompletableFuture.supplyAsync({
                    raceConfirmation(seed.version).post("$PATH/$id/redesignation/confirm")
                }, executor)
                try {
                    var waitingRelation: String? = null
                    assertThat(
                        awaitTrue {
                            if (confirmation.isDone) {
                                val early = confirmation.get()
                                throw AssertionError(
                                    "confirmation completed before the request lock: " +
                                        "HTTP ${early.statusCode}, body=${early.body.asString()}",
                                )
                            }
                            waitingRelation = db.confirmationLockWaitRelation(blockerPid)
                            waitingRelation != null
                        },
                    ).describedAs(
                        "the real HTTP confirmation must be waiting for the request row; sessions=%s",
                        db.lockWaitDiagnostics(),
                    ).isTrue()
                    assertThat(waitingRelation).isEqualTo("protected_account_requests")
                    json().body(mapOf("reason" to "concurrent customer close"))
                        .post("/api/v1/accounts/${seed.designatedAccount}/close")
                        .then().statusCode(200).body("status", org.hamcrest.Matchers.equalTo("CLOSED"))
                } finally {
                    requestLock.commit()
                }
                val response = confirmation.get(30, TimeUnit.SECONDS)
                assertConfirmationRejected(response.statusCode, id, oldSource)
            }
        }
    }

    @Test
    @TestSecurity(user = "legal-rd-reject", roles = [INTAKE, OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd-reject"),
            Claim(key = "sub", value = "legal-rd-reject"),
        ],
    )
    fun `foreign accounts are hidden and stale decisions cannot affect a replacement designation`() {
        val party = UUID.randomUUID()
        val (id, oldSource) = seedEstablished(party)
        val foreign = db.seedAccount(UUID.randomUUID())
        json().body(mapOf("letterReference" to "LTR-1", "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then().statusCode(200)

        json().body(mapOf("accountId" to foreign, "documentReference" to "S"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(404)
        json().body(mapOf("accountId" to UUID.randomUUID(), "documentReference" to "S"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(404)
        // The protected account itself is never a source.
        val protectedAccount = UUID.fromString(
            db.query("SELECT account_id FROM protected_account_requests WHERE id = ?", id),
        )
        json().body(mapOf("accountId" to protectedAccount, "documentReference" to "S"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(400)
        assertThat(db.query("SELECT redesignation_status FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo("REQUESTED")

        val own = db.seedAccount(party)
        val originalVersion = json().body(mapOf("accountId" to own, "documentReference" to "S"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(200)
            .extract().jsonPath().getLong("redesignation.reviewVersion")
        takenBy(id, "redesignation_designated_by", "i")
        takenBy(id, "redesignation_requested_by", "o")
        rejection(originalVersion, "signature mismatch").post("$PATH/$id/redesignation/reject")
            .then().statusCode(200).extract().jsonPath().also {
                assertThat(it.getString("redesignation.status")).isEqualTo("REQUESTED")
                assertThat(it.getString("redesignation.lastRejectionReason")).isEqualTo("signature mismatch")
                assertThat(it.getString("enforcedAccountId")).isEqualTo(oldSource.toString())
            }

        val replacement = json().body(mapOf("accountId" to own, "documentReference" to "S-REPLACEMENT"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(200).extract().jsonPath()
        val replacementVersion = replacement.getLong("redesignation.reviewVersion")
        assertThat(replacementVersion).isGreaterThan(originalVersion)
        takenBy(id, "redesignation_designated_by", "i")
        val beforeEvents = db.outboxTypes(id)

        json().body("""{"expectedVersion":$replacementVersion.5}""")
            .post("$PATH/$id/redesignation/confirm").then().statusCode(400)
        json().body("""{"expectedVersion":"$replacementVersion","reason":"invalid version"}""")
            .post("$PATH/$id/redesignation/reject").then().statusCode(400)
        confirmation(-1).post("$PATH/$id/redesignation/confirm").then().statusCode(400)
        rejection(replacementVersion, "x".repeat(501)).post("$PATH/$id/redesignation/reject").then().statusCode(400)
        confirmation(originalVersion).post("$PATH/$id/redesignation/confirm").then().statusCode(409)
            .body("code", org.hamcrest.Matchers.equalTo("CONCURRENT_MODIFICATION"))
        rejection(originalVersion, "stale review").post("$PATH/$id/redesignation/reject").then().statusCode(409)
            .body("code", org.hamcrest.Matchers.equalTo("CONCURRENT_MODIFICATION"))
        val unchanged = request().get("$PATH/$id").then().statusCode(200).extract().jsonPath()
        assertThat(unchanged.getString("redesignation.status")).isEqualTo("DESIGNATED")
        assertThat(unchanged.getString("redesignation.designationDocumentReference")).isEqualTo("S-REPLACEMENT")
        assertThat(unchanged.getLong("redesignation.reviewVersion")).isEqualTo(replacementVersion)
        assertThat(unchanged.getString("enforcedAccountId")).isEqualTo(oldSource.toString())
        assertThat(db.outboxTypes(id)).containsExactlyInAnyOrderElementsOf(beforeEvents)

        val confirmed = confirmation(replacementVersion).post("$PATH/$id/redesignation/confirm")
            .then().statusCode(200).extract().jsonPath()
        assertThat(confirmed.getString("redesignation.status")).isEqualTo("COMPLETED")
        assertThat(confirmed.getString("enforcedAccountId")).isEqualTo(own.toString())
    }

    @Test
    @TestSecurity(user = "legal-rd-sweep", roles = [OFFICER, APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd-sweep"),
            Claim(key = "sub", value = "legal-rd-sweep"),
        ],
    )
    fun `the real sweep gets past 200 permanently failing rows, escalates a newer call and records failures`() {
        val party = UUID.randomUUID()
        val (id, _) = seedEstablished(party)
        // A call made 20 days ago: due 6 days ago under the 14-calendar-day default.
        json().body(mapOf("letterReference" to "LTR-OLD", "requestedOn" to today.minusDays(20).toString()))
            .post("$PATH/$id/redesignation").then().statusCode(200)
        installPoisonTrigger()
        // The trigger exists before any poisoned row is eligible; otherwise a concurrent sweep can
        // escalate one during seeding, before the trigger installation.
        // The 200 oldest rows fail every update. The good row is newer than the whole first page.
        val poisoned = (1..200).map {
            val (id, _) = seedEstablished(UUID.randomUUID())
            db.sql(
                "UPDATE protected_account_requests SET redesignation_status = 'REQUESTED', " +
                    "redesignation_requested_by = 'o', redesignation_requested_by_sub = 'o', " +
                    "redesignation_requested_on = ?, " +
                    "redesignation_letter_ref = 'POISON', redesignation_due_by = ?, " +
                    "redesignation_deadline_basis = 'test', redesignation_requested_at = now() " +
                    "WHERE id = ?",
                today.minusDays(20),
                today.minusDays(7),
                id,
            )
            id
        }

        assertThat(awaitTrue { db.outboxTypes(id).contains("ProtectedAccountRedesignationEscalated") }).isTrue()
        Thread.sleep(SETTLE_MILLIS) // several more sweeps
        assertThat(db.outboxTypes(id).count { it == "ProtectedAccountRedesignationEscalated" }).isEqualTo(1)
        poisoned.forEach { poisonedId ->
            assertThat(
                db.query(
                    "SELECT redesignation_escalated_at FROM protected_account_requests WHERE id = ?",
                    poisonedId,
                ),
            ).isNull()
            assertThat(db.outboxTypes(poisonedId)).doesNotContain("ProtectedAccountRedesignationEscalated")
        }
        assertThat(registry.counter("openbank.protected_account.escalation.failures", "kind", "re-designation").count())
            .isGreaterThanOrEqualTo(200.0)
        db.sql("DROP TRIGGER pa_rd_poison ON protected_account_requests")

        val page = request().queryParam("status", "ESTABLISHED").queryParam("overdue", "true")
            .queryParam("size", 200).queryParam("page", 1)
            .get(PATH).then().log().ifValidationFails().statusCode(200).extract().jsonPath()
        val ids = page.getList<String>("items.id")
        assertThat(ids).contains(id.toString())
        assertThat(page.getList<Boolean>("items.overdue")).allMatch { it }
        assertThat(page.getString("items[0]")).doesNotContain("debtorLegalName").doesNotContain("courtNotice")

        val otherStatus = request()
            .queryParam("status", "WITHDRAWN")
            .queryParam("overdue", "true")
            .queryParam("size", 200)
            .get(PATH).then().log().ifValidationFails().statusCode(200).extract().jsonPath().getList<String>("items.id")
        assertThat(otherStatus).doesNotContain(id.toString())
        assertThat(otherStatus).doesNotContainAnyElementsOf(poisoned.map(UUID::toString))

        val notOverdue = request().queryParam("overdue", "false").queryParam("size", 200)
            .get(PATH).then().log().ifValidationFails().statusCode(200).extract().jsonPath().getList<String>("items.id")
        assertThat(notOverdue).doesNotContain(id.toString())
    }

    @Test
    @TestSecurity(user = "legal-rd-list", roles = [AUDITOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "legal-rd-list"),
            Claim(key = "sub", value = "legal-rd-list"),
        ],
    )
    fun `the list pages, validates its filters and an auditor may read but not act`() {
        repeat(3) { seedEstablished(UUID.randomUUID()) }
        val first = request().queryParam(
            "size",
            2,
        ).get(PATH).then().log().ifValidationFails().statusCode(200).extract().jsonPath()
        assertThat(first.getList<String>("items")).hasSize(2)
        assertThat(first.getBoolean("hasMore")).isTrue()
        val second = request().queryParam(
            "size",
            2,
        ).queryParam("page", 1).get(PATH).then().log().ifValidationFails().statusCode(200)
            .extract().jsonPath().getList<String>("items.id")
        assertThat(second).doesNotContainAnyElementsOf(first.getList("items.id"))

        request().queryParam("status", "NOPE").get(PATH).then().statusCode(400)
        request().queryParam("overdue", "maybe").get(PATH).then().statusCode(400)
        request().queryParam("size", 0).get(PATH).then().statusCode(400)
        request().queryParam("size", 201).get(PATH).then().statusCode(400)
        json().body(mapOf("letterReference" to "L", "requestedOn" to today.toString()))
            .post("$PATH/${UUID.randomUUID()}/redesignation").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR", "ROLE_ADMIN"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "operator"),
            Claim(key = "sub", value = "operator"),
        ],
    )
    fun `a generic operator can neither list nor re-designate`() {
        request().get(PATH).then().statusCode(403)
        json().body(mapOf("letterReference" to "L", "requestedOn" to today.toString()))
            .post("$PATH/${UUID.randomUUID()}/redesignation").then().statusCode(403)
        confirmation(0).post("$PATH/${UUID.randomUUID()}/redesignation/confirm").then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [OFFICER, APPROVER, AUDITOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "sub", value = "sa"),
        ],
    )
    fun `a machine principal holding legal roles is refused`() {
        val (id, _) = seedEstablished(UUID.randomUUID())
        request().get(PATH).then().statusCode(403)
        json().body(mapOf("letterReference" to "L", "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then().statusCode(403)
        assertThat(db.query("SELECT redesignation_status FROM protected_account_requests WHERE id = ?", id)).isNull()
    }

    /** Hands a stored step to another person: username and `sub` change together. */
    private fun takenBy(id: UUID, step: String, person: String) =
        db.sql("UPDATE protected_account_requests SET $step = '$person', ${step}_sub = '$person' WHERE id = ?", id)

    private fun assertConfirmationRejected(status: Int, id: UUID, oldSource: UUID) {
        assertThat(status).isEqualTo(422)
        assertThat(db.query("SELECT redesignation_status FROM protected_account_requests WHERE id = ?", id))
            .isEqualTo("DESIGNATED")
        assertThat(
            db.query(
                "SELECT debtor_enforced_account_id FROM protected_account_requests WHERE id = ?",
                id,
            ),
        ).isEqualTo(oldSource.toString())
        assertThat(db.outboxTypes(id)).doesNotContain("ProtectedAccountEnforcedAccountRedesignated")
    }

    private data class DesignationSeed(
        val established: Pair<UUID, UUID>,
        val designatedAccount: UUID,
        val version: Long,
    )

    private fun seedDesignationForConfirmation(party: UUID): DesignationSeed {
        val (id, oldSource) = seedEstablished(party)
        val designatedAccount = db.seedAccount(party)
        json().body(mapOf("letterReference" to "LTR-RACE", "requestedOn" to today.toString()))
            .post("$PATH/$id/redesignation").then().statusCode(200)
        val version = json().body(mapOf("accountId" to designatedAccount, "documentReference" to "SIGNED-RACE"))
            .post("$PATH/$id/redesignation/designation").then().statusCode(200)
            .extract().jsonPath().getLong("redesignation.reviewVersion")
        db.sql(
            "UPDATE protected_account_requests SET redesignation_requested_by = 'intake-race', " +
                "redesignation_requested_by_sub = 'intake-race', " +
                "redesignation_designated_by = 'officer-race', " +
                "redesignation_designated_by_sub = 'officer-race' WHERE id = ?",
            id,
        )
        return DesignationSeed(id to oldSource, designatedAccount, version)
    }

    private fun installPoisonTrigger() {
        db.sql(
            "CREATE OR REPLACE FUNCTION pa_rd_poison() RETURNS trigger AS ${'$'}${'$'} BEGIN " +
                "RAISE EXCEPTION 'poisoned row'; END ${'$'}${'$'} LANGUAGE plpgsql",
        )
        db.sql(
            "CREATE TRIGGER pa_rd_poison BEFORE UPDATE ON protected_account_requests FOR EACH ROW " +
                "WHEN (OLD.redesignation_letter_ref = 'POISON') EXECUTE FUNCTION pa_rd_poison()",
        )
    }

    /** An ESTABLISHED request whose enforced account is a seeded account of [party]; returns (id, source). */
    private fun seedEstablished(party: UUID): Pair<UUID, UUID> {
        val id = db.seedPending(party, today)
        val protectedAccount = db.seedAccount(party)
        val source = db.seedAccount(party)
        db.sql(
            """
            UPDATE protected_account_requests SET status = 'ESTABLISHED', approved_by = 'approver-x',
                approved_by_sub = 'approver-x',
                opened_account_id = ?, account_id = ?, established_on = ?, debtor_enforced_account_id = ?
            WHERE id = ?
            """.trimIndent(),
            protectedAccount,
            protectedAccount,
            today,
            source,
            id,
        )
        return id to source
    }

    private fun awaitTrue(ready: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + BUDGET_NANOS
        while (System.nanoTime() < deadline) {
            if (ready()) return true
            Thread.sleep(POLL_MILLIS)
        }
        return ready()
    }

    private fun request(): RequestSpecification = given().header("Idempotency-Key", UUID.randomUUID().toString())

    private fun confirmation(version: Long): RequestSpecification = json().body(mapOf("expectedVersion" to version))

    private fun raceConfirmation(version: Long): RequestSpecification = confirmation(version).config(
        io.restassured.RestAssured.config().httpClient(
            HttpClientConfig.httpClientConfig().setParam("http.socket.timeout", HTTP_SOCKET_TIMEOUT_MILLIS),
        ),
    )

    private fun rejection(version: Long, reason: String): RequestSpecification =
        json().body(mapOf("expectedVersion" to version, "reason" to reason))

    private fun json(): RequestSpecification = request().contentType(ContentType.JSON)

    private companion object {
        const val PATH = "/api/v1/protected-account-requests"
        const val INTAKE = "ROLE_LEGAL_INTAKE"
        const val OFFICER = "ROLE_LEGAL_OFFICER"
        const val APPROVER = "ROLE_LEGAL_APPROVER"
        const val OPERATOR = "ROLE_OPERATOR"
        const val AUDITOR = "ROLE_AUDITOR"
        const val UI = "openbank-admin-ui"
        const val POLL_MILLIS = 250L
        const val SETTLE_MILLIS = 5_000L
        const val BUDGET_NANOS = 30_000_000_000L
        const val HTTP_SOCKET_TIMEOUT_MILLIS = 45_000
    }
}
