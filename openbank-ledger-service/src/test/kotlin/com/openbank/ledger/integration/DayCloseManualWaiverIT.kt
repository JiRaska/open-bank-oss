// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.CloseParticipationUseCase
import com.openbank.ledger.application.port.`in`.ReportParticipationCommand
import com.openbank.ledger.application.port.out.AccountingDayRepository
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.application.usecase.CloseParticipantsConfig
import com.openbank.ledger.domain.model.AccountingDayStatus
import com.openbank.ledger.domain.model.ParticipationOutcome
import com.openbank.ledger.domain.model.TieOutRunRecord
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.ledger.infrastructure.persistence.repository.JournalReadWatermark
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
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** An already-running cron can tie out a day after scheduler.pause(). This profile tests the manual path alone. */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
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
        given().contentType("application/json").post(day).then().statusCode(201)
        given().contentType("application/json").post("$day/transitions/CUTOFF").then().statusCode(200)
        reportAndReconcile(date)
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

    private fun reportAndReconcile(date: LocalDate) = onEventLoop {
        participantsConfig.participants().filterKeys { it != "interest" }.forEach { (name, declared) ->
            participation.report(
                ReportParticipationCommand(date, name, ParticipationOutcome.RAN, 0, 0, null, declared.principal()),
            )
        }
        val at = Instant.now()
        tieOutRuns.save(
            TieOutRunRecord(
                UUID.randomUUID(), date, at, TieOutRunStatus.OK, 4, 0, 0,
                startedAt = at, journalCount = journalWatermark.countThrough(date),
                journalFingerprint = journalWatermark.populationThrough(date).fingerprint,
            ),
        )
    }

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }
}
