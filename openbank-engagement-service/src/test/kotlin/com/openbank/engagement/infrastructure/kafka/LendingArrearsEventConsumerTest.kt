// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.infrastructure.kafka

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.engagement.application.port.out.AdverseStateRepository
import com.openbank.engagement.application.port.out.LoanArrearsRepository
import com.openbank.engagement.application.port.out.PartyArrearsPort
import com.openbank.engagement.domain.model.AdverseState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.UUID

class LendingArrearsEventConsumerTest {

    private val adverseState = mockk<AdverseStateRepository>(relaxed = true)
    private val loanArrears = mockk<LoanArrearsRepository>()
    private val partyArrears = mockk<PartyArrearsPort>()
    private val consumer = LendingArrearsEventConsumer(adverseState, loanArrears, partyArrears, ObjectMapper())

    @Test
    fun `a positive daysPastDue sets ARREARS active`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(loanId, partyId, true, Instant.parse("2026-08-07T00:00:00Z")) } returns true

        consumer.consume(stageChanged(loanId, partyId, daysPastDue = 45))

        coVerify { adverseState.setActive(partyId, AdverseState.ARREARS, any()) }
        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    @Test
    fun `daysPastDue back to zero clears ARREARS only when no loan of the party stays overdue`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(loanId, partyId, false, Instant.parse("2026-08-07T00:00:00Z")) } returns false
        coEvery { partyArrears.hasOverdueLoan(partyId) } returns false

        consumer.consume(stageChanged(loanId, partyId, daysPastDue = 0))

        coVerify { adverseState.clearActive(partyId, AdverseState.ARREARS) }
        coVerify(exactly = 0) { adverseState.setActive(any(), any(), any()) }
    }

    @Test
    fun `curing one loan keeps ARREARS while another loan of the party is still overdue`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(loanId, partyId, false, Instant.parse("2026-08-07T00:00:00Z")) } returns true

        consumer.consume(stageChanged(loanId, partyId, daysPastDue = 0))

        coVerify { adverseState.setActive(partyId, AdverseState.ARREARS, any()) }
        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    @Test
    fun `a cure does not clear ARREARS while lending still reports an overdue loan`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(loanId, partyId, false, Instant.parse("2026-08-07T00:00:00Z")) } returns false
        coEvery { partyArrears.hasOverdueLoan(partyId) } returns true

        consumer.consume(stageChanged(loanId, partyId, daysPastDue = 0))

        coVerify { adverseState.setActive(partyId, AdverseState.ARREARS, any()) }
        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    @Test
    fun `a lending arrears read failure does not clear ARREARS`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(loanId, partyId, false, Instant.parse("2026-08-07T00:00:00Z")) } returns false
        coEvery { partyArrears.hasOverdueLoan(partyId) } throws TransientDbFailure()

        assertThrows<TransientDbFailure> {
            runBlocking { consumer.consume(stageChanged(loanId, partyId, daysPastDue = 0)) }
        }

        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    @Test
    fun `a date-only asOf is accepted when occurredAt is absent`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery {
            loanArrears.record(loanId, partyId, true, Instant.parse("2026-07-01T00:00:00Z"))
        } returns true

        consumer.consume(
            """{"eventType":"loan.stage_changed","loanId":"$loanId","partyId":"$partyId",""" +
                """"daysPastDue":40,"asOf":"2026-07-01"}""",
        )

        coVerify { loanArrears.record(loanId, partyId, true, Instant.parse("2026-07-01T00:00:00Z")) }
    }

    @Test
    fun `an unrelated event type is ignored`(): Unit = runBlocking {
        consumer.consume("""{"eventType":"loan.disbursed","loanId":"${UUID.randomUUID()}"}""")
        coVerify(exactly = 0) { loanArrears.record(any(), any(), any(), any()) }
        coVerify(exactly = 0) { adverseState.setActive(any(), any(), any()) }
        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    @Test
    fun `malformed payload is acked without applying anything or throwing`(): Unit = runBlocking {
        consumer.consume("not json")
        consumer.consume("""{"eventType":"loan.stage_changed"}""") // no partyId
        consumer.consume(
            """{"eventType":"loan.stage_changed","partyId":"${UUID.randomUUID()}","daysPastDue":3,""" +
                """"occurredAt":"2026-08-07T00:00:00Z"}""",
        ) // no loanId
        consumer.consume(
            """{"eventType":"loan.stage_changed","loanId":"${UUID.randomUUID()}",""" +
                """"partyId":"${UUID.randomUUID()}","occurredAt":"2026-08-07T00:00:00Z"}""",
        ) // no daysPastDue
        consumer.consume(
            """{"eventType":"loan.stage_changed","loanId":"${UUID.randomUUID()}",""" +
                """"partyId":"${UUID.randomUUID()}","daysPastDue":3}""",
        ) // no observation time
        coVerify(exactly = 0) { loanArrears.record(any(), any(), any(), any()) }
        coVerify(exactly = 0) { adverseState.setActive(any(), any(), any()) }
        coVerify(exactly = 0) { adverseState.clearActive(any(), any()) }
    }

    /** The #5698 half a malformed-payload test can never reach — the write must ESCAPE. */
    @Test
    fun `a transient write failure is retried and RETHROWN so the connector dead-letters`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val loanId = UUID.randomUUID()
        coEvery { loanArrears.record(any(), any(), any(), any()) } throws TransientDbFailure()

        assertThrows<TransientDbFailure> {
            runBlocking {
                consumer.consume(stageChanged(loanId, partyId, daysPastDue = 45))
            }
        }

        coVerify(exactly = 3) { loanArrears.record(loanId, partyId, true, Instant.parse("2026-08-07T00:00:00Z")) }
        coVerify(exactly = 0) { adverseState.setActive(any(), any(), any()) }
    }

    private fun stageChanged(loanId: UUID, partyId: UUID, daysPastDue: Int): String =
        """{"eventType":"loan.stage_changed","loanId":"$loanId","partyId":"$partyId",""" +
            """"previousStage":"STAGE_1","newStage":"STAGE_2","daysPastDue":$daysPastDue,""" +
            """"period":"2026-08","asOf":"2026-08-07","occurredAt":"2026-08-07T00:00:00Z"}"""
}
