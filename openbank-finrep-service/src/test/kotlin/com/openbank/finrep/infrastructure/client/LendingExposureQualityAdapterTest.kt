// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.client

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.libs.domain.error.UpstreamFailure
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

class LendingExposureQualityAdapterTest {
    private val asOf = LocalDate.of(2026, 11, 30)
    private var calls = 0

    private val complete = """{"asOf":"2026-11-30","cycleStatus":null,"unassessedLoans":1,
        "loansWithForeignCurrencySecurity":2,"reschedulesWithoutMeasure":3,"lines":[{"currency":"CZK",
        "stage":"STAGE_2","daysPastDue":40,"forborne":false,"nonPerformingBeforeForbearance":null,
        "nonPerformingSinceForbearance":false,
        "demonstrationModel":true,"outstandingPrincipal":10.5,"expectedCreditLoss":1,"collateralReceived":0,
        "guaranteesReceived":0}]}"""

    private fun read(body: String, enabled: Boolean = true): ExposureQualityLookup = runBlocking {
        LendingExposureQualityAdapter(
            object : LendingExposureQualityRestClient {
                override fun exposureQuality(asOf: String): Uni<ExposureQualityResponse> {
                    calls++
                    return Uni.createFrom().item(jacksonObjectMapper().readValue<ExposureQualityResponse>(body))
                }
            },
            enabled,
        ).exposureQualityAt(asOf)
    }

    @Test
    fun `switched off it asks nobody and gives a reason`() {
        assertThat(read(complete, enabled = false).unavailableReason).contains("openbank.finrep.lending.enabled")
        assertThat(calls).isZero()
    }

    @Test
    fun `an unknown status before forbearance and a missing cycle stay unknown`() {
        val quality = read(complete).result!!

        assertThat(quality.cycleStatus).isNull()
        assertThat(quality.unassessedLoans).isEqualTo(1)
        assertThat(quality.lines.single().nonPerformingBeforeForbearance).isNull()
        assertThat(quality.lines.single().nonPerforming).isFalse()
    }

    @Test
    fun `an answer that would misclassify a loan fails instead`() {
        val broken = listOf(
            complete.replace("STAGE_2", "STAGE_4"),
            complete.replace("\"asOf\":\"2026-11-30\"", "\"asOf\":\"2026-10-31\""),
            complete.replace("\"daysPastDue\":40,", ""),
            complete.replace("\"forborne\":false,", ""),
            complete.replace("\"demonstrationModel\":true,", ""),
            complete.replace("\"unassessedLoans\":1,", ""),
            complete.replace("\"loansWithForeignCurrencySecurity\":2,", ""),
            complete.replace("\"reschedulesWithoutMeasure\":3,", ""),
            complete.replace("\"nonPerformingSinceForbearance\":false,", ""),
        )
        for (body in broken) {
            assertThat(body).isNotEqualTo(complete)
            assertThatThrownBy { read(body) }.describedAs(body).isInstanceOf(UpstreamFailure::class.java)
        }
    }
}
