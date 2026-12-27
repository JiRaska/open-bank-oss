// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.openbank.lending.application.port.out.AccountingDayClosedException
import com.openbank.lending.infrastructure.servicing.LendingCloseJobs
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.libs.domain.error.DomainException
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class LedgerCallGuardTest {

    private val request = PostJournalRequest(
        idempotencyKey = "loan:42:inst:1:accrual",
        transactionId = UUID.randomUUID(),
        entryDate = "2026-05-30",
        valueDate = "2026-05-30",
        description = null,
        lines = emptyList(),
        createdBy = UUID.randomUUID(),
    )

    private fun failureFor(status: Int, body: String): Throwable? {
        val client = mockk<LedgerRestClient>()
        every { client.postJournal(any()) } returns Uni.createFrom().failure(
            WebApplicationException(Response.status(status).entity(body).build()),
        )
        return runCatching { LedgerCallGuard(client).postJournal(request).await().indefinitely() }.exceptionOrNull()
    }

    @Test
    fun `only the closed-day refusal gets its own type`() {
        val closed = failureFor(409, """{"error":"closed","code":"ACCOUNTING_DAY_CLOSED"}""")

        assertThat(closed).isInstanceOf(AccountingDayClosedException::class.java)
        assertThat(LendingCloseJobs.isClosedDayRejection(RuntimeException(closed))).isTrue()
        for ((status, body) in listOf(
            409 to """{"code":"ACCOUNTING_PERIOD_FROZEN"}""",
            409 to """{"code":"ACCOUNTING_YEAR_CLOSED"}""",
            409 to "",
            503 to """{"code":"ACCOUNTING_DAY_CLOSED"}""",
        )) {
            assertThat(failureFor(status, body)).isInstanceOf(WebApplicationException::class.java)
        }
    }

    @Test
    fun `an endpoint answers a closed day with 409 and a text of its own`() {
        val closed = failureFor(409, """{"error":"ledger detail","code":"ACCOUNTING_DAY_CLOSED"}""")

        val response = DomainExceptionMapper().toResponse(closed as DomainException)

        assertThat(response.status).isEqualTo(409)
        val problem = response.entity as ProblemDetail
        assertThat(problem.detail).isEqualTo("The ledger refused a posting into a closed accounting day")
        assertThat(problem.toString()).doesNotContain("ledger detail")
    }

    @Test
    fun `a closed day is neither retried nor counted against the ledger`() {
        for (name in listOf("postJournal", "postJournalWithHeaders")) {
            val method = LedgerCallGuard::class.java.getMethod(name, PostJournalRequest::class.java)
            assertThat(method.getAnnotation(Retry::class.java).abortOn.toList())
                .containsExactly(AccountingDayClosedException::class)
            assertThat(method.getAnnotation(CircuitBreaker::class.java).skipOn.toList())
                .containsExactly(AccountingDayClosedException::class)
        }
    }

    @Test
    fun `delegates the journal post to the ledger rest client unchanged`() {
        val client = mockk<LedgerRestClient>()
        val gl = UUID.fromString("a0000000-0000-0000-0000-000000001200")
        val request = PostJournalRequest(
            idempotencyKey = "loan:42:disbursement",
            transactionId = UUID.nameUUIDFromBytes("loan:42:disbursement".toByteArray()),
            entryDate = "2026-05-30",
            valueDate = "2026-05-30",
            description = "Lending disbursement: loan:42:disbursement",
            lines = listOf(
                JournalLineRequest(gl, "DEBIT", BigDecimal("12000.00"), "EUR", null, BigDecimal("12000.00"), "EUR"),
            ),
            createdBy = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
        )
        val response = JournalResponse(id = UUID.randomUUID(), transactionId = request.transactionId, status = "POSTED")
        every { client.postJournal(request) } returns Uni.createFrom().item(response)

        val result = LedgerCallGuard(client).postJournal(request).await().indefinitely()

        assertThat(result).isEqualTo(response)
    }
}
