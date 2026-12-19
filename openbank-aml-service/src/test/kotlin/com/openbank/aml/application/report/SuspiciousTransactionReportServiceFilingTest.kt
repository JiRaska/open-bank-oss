// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.aml.application.report

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.openbank.aml.application.port.out.SuspiciousTransactionReportRepository
import com.openbank.aml.domain.report.ReportState
import com.openbank.aml.domain.report.SuspiciousTransactionReport
import com.openbank.libs.fincrime.vocabulary.FincrimeVocabularyJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class SuspiciousTransactionReportServiceFilingTest {
    private val now = Instant.parse("2026-06-01T12:00:00Z")
    private val reportId = UUID.fromString("00000000-0000-4000-8000-00000000f101")
    private val approved = SuspiciousTransactionReport.draft(
        reportId,
        UUID.fromString("00000000-0000-4000-8000-00000000f102"),
        "synthetic narrative",
        listOf(UUID.fromString("00000000-0000-4000-8000-00000000f103")),
        emptyList(),
        "alice",
        now.minusSeconds(7200),
    ).approve("bob", now.minusSeconds(3600))

    private val repo = mockk<SuspiciousTransactionReportRepository>().also {
        coEvery { it.find(reportId) } returns approved
        coEvery { it.update(any(), any(), any()) } returns true
    }
    private val service = SuspiciousTransactionReportService(
        repo,
        DecisionOutcomes(
            FincrimeVocabularyJson.compile(
                File("src/main/resources/aml/decision-outcomes.provisional.json").readText(),
            ),
        ),
        ObjectMapper().registerModule(JavaTimeModule()),
        Clock.fixed(now, ZoneOffset.UTC),
    )

    private fun file(reference: String?, filedAt: Instant?, receipt: String? = null): SuspiciousTransactionReport =
        runBlocking {
            service.recordFiling(reportId, reference, filedAt, "CONFIRMED_SUSPICION", "carol", receipt)
        }

    @Test
    fun `missing or blank FAU reference is a 400-class refusal and nothing is saved`() {
        listOf(null, "  ").forEach { ref ->
            assertThatThrownBy { file(ref, now.minusSeconds(60)) }.isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { repo.update(any(), any(), any()) }
    }

    @Test
    fun `missing or future filedAt is refused`() {
        assertThatThrownBy { file("FAU-1", null) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { file("FAU-1", now.plusSeconds(1)) }.isInstanceOf(IllegalArgumentException::class.java)
        coVerify(exactly = 0) { repo.update(any(), any(), any()) }
    }

    @Test
    fun `a malformed receipt hash is refused`() {
        assertThatThrownBy { file("FAU-1", now.minusSeconds(60), "not-a-hash") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `filing evidence is saved with the recording officer and server recording time`() {
        val filed = file("FAU-1", now.minusSeconds(60), "0f".repeat(32))
        assertThat(filed.state).isEqualTo(ReportState.FILED)
        assertThat(filed.filingReference).isEqualTo("FAU-1")
        assertThat(filed.filedAt).isEqualTo(now.minusSeconds(60))
        assertThat(filed.filingRecordedBy).isEqualTo("carol")
        assertThat(filed.filingRecordedAt).isEqualTo(now)
        assertThat(filed.filingReceiptSha256).isEqualTo("0f".repeat(32))
        coVerify(exactly = 1) { repo.update(filed, ReportState.APPROVED, any()) }
    }
}
