// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.libs.domain.error.UpstreamFailure
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

class LendingAllowanceMovementAdapterTest {
    private val from = LocalDate.of(2026, 1, 1)
    private val to = LocalDate.of(2026, 11, 30)
    private val json = jacksonObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val asked = mutableListOf<Pair<String, String>>()

    private val complete = """{"from":"2026-01-01","to":"2026-11-30","cycleStatus":null,"unassessedLoans":1,
        "endedLoansWithoutRelease":2,"loansWithModelChange":3,"loansModified":4,"loansOnDemonstrationModel":5,
        "lines":[{"currency":"CZK","stage":"STAGE_2","opening":10.5,"origination":2,"firstAssessment":1,
        "creditRiskChange":-3,"derecognition":-0.5,"writeOff":-4,"closing":6.0}],
        "transfers":[{"currency":"CZK","fromStage":"STAGE_1","toStage":"STAGE_3","loans":2,
        "outstandingPrincipal":99.9}]}"""

    private fun read(body: String, enabled: Boolean = true): AllowanceMovementLookup = runBlocking {
        LendingAllowanceMovementAdapter(
            object : LendingAllowanceMovementRestClient {
                override fun allowanceMovements(from: String, to: String): Uni<AllowanceMovementResponse> {
                    asked += from to to
                    return Uni.createFrom().item(json.readValue<AllowanceMovementResponse>(body))
                }
            },
            enabled,
        ).allowanceMovements(from, to)
    }

    @Test
    fun `switched off it asks nobody and gives a reason`() {
        assertThat(read(complete, enabled = false).unavailableReason).contains("openbank.finrep.lending.enabled")
        assertThat(asked).isEmpty()
    }

    @Test
    fun `the counts, lines and transfers arrive in their own fields`() {
        val movements = read(complete).result!!

        assertThat(asked).containsExactly("2026-01-01" to "2026-11-30")
        assertThat(movements.cycleStatus).isNull()
        assertThat(
            listOf(
                movements.unassessedLoans,
                movements.endedLoansWithoutRelease,
                movements.loansWithModelChange,
                movements.loansModified,
                movements.loansOnDemonstrationModel,
            ),
        ).containsExactly(1, 2, 3, 4, 5)
        val line = movements.lines.single()
        assertThat(line.stage).isEqualTo(LoanStage.STAGE_2)
        assertThat(line.writeOff).isEqualByComparingTo("-4")
        assertThat(line.derecognition).isEqualByComparingTo("-0.5")
        val transfer = movements.transfers.single()
        assertThat(transfer.fromStage to transfer.toStage).isEqualTo(LoanStage.STAGE_1 to LoanStage.STAGE_3)
    }

    @Test
    fun `an answer that is incomplete or contradicts itself fails instead`() {
        val fields = listOf(
            "unassessedLoans", "endedLoansWithoutRelease", "loansWithModelChange", "loansModified",
            "loansOnDemonstrationModel", "opening", "origination", "firstAssessment", "creditRiskChange",
            "derecognition", "writeOff", "closing", "outstandingPrincipal",
        )
        val broken = fields.map { complete.replace("\"$it\"", "\"renamed\"") } + listOf(
            complete.replace("STAGE_2", "STAGE_4"),
            complete.replace("\"toStage\":\"STAGE_3\"", "\"toStage\":\"STAGE_1\""),
            complete.replace("\"fromStage\":\"STAGE_1\"", "\"fromStage\":\"STAGE_4\""),
            complete.replace("\"toStage\":\"STAGE_3\"", "\"toStage\":\"STAGE_4\""),
            complete.replace("\"closing\":6.0", "\"closing\":6.01"),
            complete.replace("\"from\":\"2026-01-01\"", "\"from\":\"2025-01-01\""),
            complete.replace("\"to\":\"2026-11-30\"", "\"to\":\"2026-10-31\""),
            complete.replace("\"lines\"", "\"renamed\""),
            complete.replace("\"transfers\"", "\"renamed\""),
        )
        for (body in broken) {
            assertThat(body).isNotEqualTo(complete)
            assertThatThrownBy { read(body) }.describedAs(body).isInstanceOf(UpstreamFailure::class.java)
        }
    }
}
