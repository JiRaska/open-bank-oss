// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.CloseParticipationUseCase
import com.openbank.ledger.application.port.`in`.ReportParticipationCommand
import com.openbank.ledger.application.port.`in`.WaiveParticipationCommand
import com.openbank.ledger.application.port.out.AccountingDayRepository
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.application.usecase.CloseParticipantsConfig
import com.openbank.ledger.domain.model.AccountingDayRecord
import com.openbank.ledger.domain.model.AccountingDayStatus
import com.openbank.ledger.domain.model.ParticipationOutcome
import com.openbank.ledger.domain.model.TieOutRunRecord
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.ledger.infrastructure.persistence.repository.JournalReadWatermark
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The manual HTTP close path, with the scheduler disabled for the whole application.
 *
 * scheduler.pause() does not stop a cron execution that is already running, so in the cron-driven
 * [DayCloseParticipantsIT] profile the accounting-day job could tie out a seeded day between seeding
 * and the HTTP call ("changed concurrently"). Every test that drives a transition by hand lives here.
 */
@QuarkusTest
@QuarkusTestResource(value = PostgresTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(DayCloseManualWaiverIT.ManualProfile::class)
class DayCloseManualWaiverIT {

    class ManualProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.ledger.close.participants-mode" to "enforce",
            "authz.enforce" to "false",
            "openbank.ledger.close.participants.interest.principal" to "service-account-openbank-interest",
        )
    }

    @Inject
    lateinit var participation: CloseParticipationUseCase

    @Inject
    lateinit var participantsConfig: CloseParticipantsConfig

    @Inject
    lateinit var journalWatermark: JournalReadWatermark

    @Inject
    lateinit var tieOutRuns: TieOutRunRepository

    @Inject
    lateinit var accountingDays: AccountingDayRepository

    private fun recordFreshTieOut(date: LocalDate) {
        onEventLoop {
            val at = Instant.now()
            tieOutRuns.save(
                TieOutRunRecord(
                    UUID.randomUUID(), date, at, TieOutRunStatus.OK, 4, 0, 0,
                    startedAt = at, journalCount = journalWatermark.countThrough(date),
                    journalFingerprint = journalWatermark.populationThrough(date).fingerprint,
                ),
            )
        }
    }

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    /** A CUTOFF day with an OK tie-out recorded after its cutoff — everything but participants. */
    private fun seedTiedOutEligibleDay(date: LocalDate, withheld: String = "interest") {
        val cutoffAt = Instant.now().minus(Duration.ofHours(2))
        onEventLoop {
            tieOutRuns.save(
                TieOutRunRecord(
                    id = UUID.randomUUID(),
                    asOf = date,
                    runAt = cutoffAt.plus(Duration.ofMinutes(30)),
                    status = TieOutRunStatus.OK,
                    accountsChecked = 4,
                    breaks = 0,
                    errors = 0,
                    startedAt = cutoffAt.plus(Duration.ofMinutes(30)),
                    journalCount = journalWatermark.countThrough(date),
                    journalFingerprint = journalWatermark.populationThrough(date).fingerprint,
                ),
            )
            val opened = AccountingDayRecord.open(date, cutoffAt.minus(Duration.ofDays(1)), SEED_ACTOR)
            val cut = opened.transitionTo(AccountingDayStatus.CUTOFF, SEED_ACTOR, cutoffAt)
            accountingDays.saveOpened(
                cut,
                OutboxMessage(aggregateId = cut.id, eventType = "AccountingDayTransitioned", payload = "{}"),
            )
        }
        othersReport(date, withheld)
        recordFreshTieOut(date)
    }

    /**
     * Every declared participant OTHER than interest reports RAN, each under its own declared
     * principal, so interest stays the one participant these scenarios hold or release the day on.
     * Read from the live config, so a participant declared later (#13167: lending, billing, ...) is
     * covered without editing this test, and a missing one cannot make a scenario vacuous.
     */
    private fun othersReport(date: LocalDate, withheld: String = "interest") = participantsConfig.participants()
        .filterKeys { it != withheld }
        .forEach { (name, declared) ->
            onEventLoop {
                participation.report(
                    ReportParticipationCommand(
                        businessDate = date,
                        participant = name,
                        outcome = ParticipationOutcome.RAN,
                        journalsPosted = 0,
                        itemsProcessed = 0,
                        reason = null,
                        callerPrincipal = declared.principal(),
                    ),
                )
            }
        }

    private fun interestReports(date: LocalDate, outcome: ParticipationOutcome, journals: Int, reason: String? = null) =
        onEventLoop {
            participation.report(
                ReportParticipationCommand(
                    businessDate = date,
                    participant = "interest",
                    outcome = outcome,
                    journalsPosted = journals,
                    itemsProcessed = journals,
                    reason = reason,
                    callerPrincipal = INTEREST_PRINCIPAL,
                ),
            )
        }.also { recordFreshTieOut(date) }

    private fun statusOf(date: LocalDate) = onEventLoop { accountingDays.findByDate(date) }?.status

    private fun seedManualDay(date: LocalDate) = seedTiedOutEligibleDay(date)

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "manual-close-operator-sub"),
            Claim(key = "preferred_username", value = "manual-close-operator"),
        ],
    )
    fun `manual HTTP tie-out succeeds after a reasoned operator waiver is recorded`() {
        val date = LocalDate.of(2019, 6, 12)
        val day = "/api/v1/ledger/accounting-days/$date"
        seedManualDay(date)
        given().contentType("application/json").body("""{"reason":"accepted outage, INC-4"}""")
            .put("$day/participants/interest/waiver").then().statusCode(200)
        val waiver = onEventLoop { participation.completeness(date) }.reported.getValue("interest")
        assertThat(waiver.outcome).isEqualTo(ParticipationOutcome.WAIVED)
        assertThat(waiver.reason).isEqualTo("accepted outage, INC-4")
        assertThat(waiver.reportedBy).isEqualTo("manual-close-operator-sub")
        given().contentType("application/json")
            .post("$day/transitions/TIED_OUT").then().statusCode(200)
        assertThat(onEventLoop { accountingDays.findByDate(date) }?.status).isEqualTo(AccountingDayStatus.TIED_OUT)
    }

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    fun `persisted source receipt retries preserve reconciliation and stale work cannot undo a waiver`() {
        val date = LocalDate.of(2019, 9, 18)
        seedManualDay(date)
        val command = ReportParticipationCommand(
            date,
            "interest",
            ParticipationOutcome.RAN,
            1,
            1,
            null,
            INTEREST_PRINCIPAL,
            sourceRunId = "a".repeat(64),
        )
        val first = onEventLoop { participation.report(command) }
        recordFreshTieOut(date)
        val replay = onEventLoop { participation.report(command) }
        assertThat(replay.reportedAt).isEqualTo(first.reportedAt)
        assertThat(onEventLoop { participation.completeness(date) }.lastWorkReportAt).isEqualTo(first.reportedAt)
        onEventLoop {
            participation.report(
                command.copy(
                    outcome = ParticipationOutcome.REFUSED,
                    journalsPosted = 0,
                    reason = "later run refused",
                    sourceRunId = "b".repeat(64),
                ),
            )
        }
        onEventLoop { participation.waive(WaiveParticipationCommand(date, "interest", "reviewed exception", "owner")) }
        assertThat(onEventLoop { participation.report(command) }.outcome).isEqualTo(ParticipationOutcome.WAIVED)
        assertThatThrownBy { onEventLoop { participation.report(command.copy(itemsProcessed = 2)) } }
            .isInstanceOf(com.openbank.ledger.domain.model.LedgerConflictException::class.java)
        given().contentType(
            "application/json",
        ).post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    fun `a new persisted source run with the same counts still needs a new reconciliation`() {
        val date = LocalDate.of(2019, 9, 19)
        seedManualDay(date)
        val command = ReportParticipationCommand(
            date,
            "interest",
            ParticipationOutcome.RAN,
            1,
            1,
            null,
            INTEREST_PRINCIPAL,
            sourceRunId = "a".repeat(64),
        )
        onEventLoop { participation.report(command) }
        recordFreshTieOut(date)
        onEventLoop { participation.report(command.copy(sourceRunId = "b".repeat(64))) }
        given().contentType(
            "application/json",
        ).post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(409)
        recordFreshTieOut(date)
        given().contentType(
            "application/json",
        ).post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    fun `manual HTTP tie-out cannot use reconciliation older than completed fee work`() {
        val date = LocalDate.of(2019, 9, 10)
        seedManualDay(date)
        // Unlike interestReports, this deliberately does not record a newer tie-out fixture.
        onEventLoop {
            participation.report(
                ReportParticipationCommand(date, "interest", ParticipationOutcome.RAN, 1, 1, null, INTEREST_PRINCIPAL),
            )
        }
        given().contentType("application/json")
            .post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(409)
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
        recordFreshTieOut(date)
        given().contentType("application/json")
            .post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    fun `manual HTTP tie-out cannot bypass a missing participant in enforce mode`() {
        val date = LocalDate.of(2019, 6, 10)
        seedManualDay(date)
        given().contentType("application/json")
            .post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(409)
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
        assertThat(onEventLoop { participation.completeness(date) }.missing).containsExactly("interest")
    }

    @Test
    @TestSecurity(user = "manual-close-operator", roles = ["ROLE_OPERATOR"])
    fun `manual HTTP tie-out cannot bypass REFUSED in enforce mode`() {
        val date = LocalDate.of(2019, 6, 11)
        seedManualDay(date)
        interestReports(date, ParticipationOutcome.REFUSED, 0, "posting refused")
        given().contentType("application/json")
            .post("/api/v1/ledger/accounting-days/$date/transitions/TIED_OUT").then().statusCode(409)
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
    }

    @Test
    @TestSecurity(user = "service-account-close-client", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "close-client"),
            Claim(key = "sub", value = "machine-sub"),
            Claim(key = "preferred_username", value = "service-account-close-client"),
            Claim(key = "client_id", value = "close-client"),
        ],
    )
    fun `machine operator cannot record a waiver while OPA is advisory`() {
        val date = LocalDate.of(2019, 6, 13)
        seedManualDay(date)
        given().contentType("application/json").body("""{"reason":"accepted outage, INC-5"}""")
            .put("/api/v1/ledger/accounting-days/$date/participants/interest/waiver").then().statusCode(403)
        assertThat(onEventLoop { participation.completeness(date) }.reported).doesNotContainKey("interest")
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "sub", value = "interest-machine-sub"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
            Claim(key = "client_id", value = "openbank-interest"),
        ],
    )
    fun `report rejects null job names without appending`() {
        val date = LocalDate.of(2019, 7, 12)
        seedManualDay(date)
        val path = "/api/v1/ledger/accounting-days/$date/participants/interest"
        for (jobs in listOf(listOf(null), listOf("accrual", null))) {
            given().contentType("application/json")
                .body(mapOf("outcome" to "RAN", "exercisedJobs" to jobs))
                .put(path).then().statusCode(400)
            assertReasonHistory(date, 0, null)
        }
        given().contentType("application/json")
            .body(
                mapOf("outcome" to "RAN", "exercisedJobs" to listOf("accrual"), "reason" to "completed accrual"),
            )
            .put(path).then().statusCode(200)
        assertReasonHistory(date, 1, "completed accrual")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-interest", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-interest"),
            Claim(key = "sub", value = "interest-machine-sub"),
            Claim(key = "preferred_username", value = "service-account-openbank-interest"),
            Claim(key = "client_id", value = "openbank-interest"),
        ],
    )
    fun `report rejects oversized reasons without appending and accepts a Unicode boundary`() {
        val date = LocalDate.of(2019, 7, 10)
        seedManualDay(date)
        val path = "/api/v1/ledger/accounting-days/$date/participants/interest"
        val boundary = "\uD83D\uDE00".repeat(1000)
        given().contentType("application/json")
            .body(mapOf("outcome" to "REFUSED", "reason" to boundary + "x"))
            .put(path).then().statusCode(400)
        assertReasonHistory(date, 0, null)
        given().contentType("application/json")
            .body(mapOf("outcome" to "REFUSED", "reason" to boundary))
            .put(path).then().statusCode(200)
        assertReasonHistory(date, 1, boundary)
        given().contentType("application/json")
            .body(mapOf("outcome" to "REFUSED", "reason" to "x".repeat(1001)))
            .put(path).then().statusCode(400)
        assertReasonHistory(date, 1, boundary)
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
    }

    @Test
    @TestSecurity(user = "reason-boundary-operator", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "reason-boundary-operator-sub"),
            Claim(key = "preferred_username", value = "reason-boundary-operator"),
        ],
    )
    fun `waiver rejects oversized reasons without appending and accepts a Unicode boundary`() {
        val date = LocalDate.of(2019, 7, 11)
        seedManualDay(date)
        val path = "/api/v1/ledger/accounting-days/$date/participants/interest/waiver"
        val boundary = "\uD83D\uDE00".repeat(1000)
        given().contentType("application/json").body(mapOf("reason" to boundary + "x"))
            .put(path).then().statusCode(400)
        assertReasonHistory(date, 0, null)
        assertThat(statusOf(date)).isEqualTo(AccountingDayStatus.CUTOFF)
        given().contentType("application/json").body(mapOf("reason" to boundary))
            .put(path).then().statusCode(200)
        assertReasonHistory(date, 1, boundary)
        given().contentType("application/json").body(mapOf("reason" to "x".repeat(1001)))
            .put(path).then().statusCode(400)
        assertReasonHistory(date, 1, boundary)
    }

    private fun assertReasonHistory(date: LocalDate, expectedCount: Int, expectedReason: String?) {
        val config = ConfigProvider.getConfig()
        val reasons = DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { db ->
            db.prepareStatement(
                "SELECT reason FROM ledger_close_participation " +
                    "WHERE business_date = ? AND participant = 'interest' ORDER BY seq",
            ).use { statement ->
                statement.setObject(1, date)
                statement.executeQuery().use { rows ->
                    readReasons(rows)
                }
            }
        }
        assertThat(reasons).hasSize(expectedCount)
        if (expectedReason != null) assertThat(reasons).containsExactly(expectedReason)
    }

    private fun readReasons(rows: ResultSet): List<String> = buildList {
        while (rows.next()) add(rows.getString(1))
    }

    private companion object {
        const val INTEREST_PRINCIPAL = "service-account-openbank-interest"
        const val SEED_ACTOR = "it-seed"
    }
}
