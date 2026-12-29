// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.client.SanctionsScreeningAdapter
import com.openbank.swift.infrastructure.client.SanctionsServiceClient
import com.openbank.swift.infrastructure.client.ScreenRequest
import com.openbank.swift.infrastructure.client.ScreenResponse
import io.mockk.coEvery
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** #15724: what `truncated` in the answer of sanctions-service does, from its JSON to the verdict. */
class SwiftUnfinishedScreeningTest {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val message = message()
    private var debtor = CLEAR
    private var creditor = CLEAR
    private val client = object : SanctionsServiceClient {
        override fun screen(request: ScreenRequest): Uni<ScreenResponse> {
            val json = if (request.name == message.beneficiaryName) creditor else debtor
            return Uni.createFrom().item(mapper.readValue(json, ScreenResponse::class.java))
        }
    }
    private val aml = mockk<AmlCasePort>().also { coEvery { it.openCase(any()) } returns Unit }
    private val screening = SwiftSanctionsScreening(
        SanctionsScreeningAdapter(client).also { it.self = it },
        SwiftScreeningCases(InMemoryScreeningCases(), aml, mockk<SwiftRepository>(), mapper, Clock.systemUTC()),
    )

    @Test
    fun `CLEAR with truncated true holds the message, for either name`(): Unit = runBlocking {
        creditor = CLEAR_CUT
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        creditor = CLEAR
        debtor = CLEAR_CUT
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
    }

    @Test
    fun `CLEAR that is not flagged releases the message`(): Unit = runBlocking {
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)
        debtor = CLEAR_COMPLETE
        creditor = CLEAR_COMPLETE
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)
    }

    @Test
    fun `a hit rejects the message whatever truncated says`(): Unit = runBlocking {
        for (field in listOf("", ""","truncated":true""", ""","truncated":false""")) {
            creditor = """{"status":"HIT","overallScore":1.0$field}"""
            assertThat(screening.screen(message)).describedAs(field).isEqualTo(SwiftScreeningVerdict.REJECT)
        }
    }

    private fun message() = SwiftMessage(
        id = UUID.fromString("5f5f5f5f-0000-4000-8000-000000000004"),
        idempotencyKey = "idem-unfinished-test",
        messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH",
        receiverBic = "IJKLMNOP",
        transactionReference = "TRX-UNFINISHED",
        relatedReference = null,
        valueDate = "20260527",
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
        orderingCustomerName = "Alice",
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1",
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
        status = SwiftStatus.VALIDATED,
        rawMt = null,
        ackReceivedAt = null,
        rejectionReason = null,
        createdAt = Instant.parse("2026-05-27T00:00:00Z"),
        updatedAt = Instant.parse("2026-05-27T00:00:00Z"),
    )

    private companion object {
        const val CLEAR = """{"status":"CLEAR","overallScore":0.0}"""
        const val CLEAR_COMPLETE = """{"status":"CLEAR","overallScore":0.0,"truncated":false}"""
        const val CLEAR_CUT = """{"status":"CLEAR","overallScore":0.0,"truncated":true}"""
    }
}
