// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.aml.infrastructure.rest

import com.openbank.aml.application.report.SuspiciousTransactionReportService
import com.openbank.aml.domain.report.OutcomeLabel
import com.openbank.aml.domain.report.SuspiciousTransactionReport
import com.openbank.aml.infrastructure.rest.dto.RecordFilingRequest
import com.openbank.aml.infrastructure.rest.dto.ReportResponse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.Principal
import java.time.Instant
import java.util.UUID

class AmlReportResourceFilingTest {
    private val t0 = Instant.parse("2026-06-01T08:00:00Z")
    private val reportId = UUID.fromString("00000000-0000-4000-8000-00000000f201")
    private val outcome = OutcomeLabel("aml.decision-outcomes", 1, "a".repeat(64), "CONFIRMED_SUSPICION")
    private val service = mockk<SuspiciousTransactionReportService>()
    private val resource = AmlReportResource(service).also { r ->
        r.identity = mockk<SecurityIdentity>().also {
            every { it.principal } returns Principal { "carol" }
        }
    }

    private fun approved() = SuspiciousTransactionReport.draft(
        reportId,
        UUID.fromString("00000000-0000-4000-8000-00000000f202"),
        "synthetic narrative",
        listOf(UUID.fromString("00000000-0000-4000-8000-00000000f203")),
        emptyList(),
        "alice",
        t0,
    ).approve("bob", t0.plusSeconds(60))

    // The real domain rules run behind the mocked service so the resource sees their refusals.
    private fun wire() {
        coEvery { service.recordFiling(reportId, any(), any(), any(), any(), any()) } coAnswers {
            val ref = requireNotNull(arg<String?>(1)) { "filingReference is required" }
            val at = requireNotNull(arg<Instant?>(2)) { "filedAt is required" }
            approved().recordFiling(ref, at, arg(4), t0.plusSeconds(900), outcome, arg(5))
        }
    }

    private fun post(request: RecordFilingRequest?): Response = runBlocking { resource.recordFiling(reportId, request) }

    @Test
    fun `an absent body or missing FAU reference is a 400`() {
        wire()
        assertThatThrownBy { post(null) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { post(RecordFilingRequest(null, t0.plusSeconds(600), "CONFIRMED_SUSPICION")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a future filedAt or a malformed receipt hash is a 400`() {
        wire()
        assertThatThrownBy { post(RecordFilingRequest("FAU-1", t0.plusSeconds(1000), "CONFIRMED_SUSPICION")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            post(RecordFilingRequest("FAU-1", t0.plusSeconds(600), "CONFIRMED_SUSPICION", "xyz"))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a complete filing returns the evidence and who recorded it`() {
        wire()
        val response = post(RecordFilingRequest("FAU-1", t0.plusSeconds(600), "CONFIRMED_SUSPICION", "ab".repeat(32)))
        val body = response.entity as ReportResponse
        assertThat(response.status).isEqualTo(200)
        assertThat(body.filingReference).isEqualTo("FAU-1")
        assertThat(body.filedAt).isEqualTo(t0.plusSeconds(600))
        assertThat(body.filingRecordedBy).isEqualTo("carol")
        assertThat(body.filingReceiptSha256).isEqualTo("ab".repeat(32))
    }
}
