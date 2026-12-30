// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.openbank.libs.iso20022.Pacs002Builder
import com.openbank.libs.iso20022.PaymentStatus
import com.openbank.libs.iso20022.PaymentStatusReport
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeMessageCheckFailedException
import com.openbank.swift.application.port.out.SchemeMessageInvalidException
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class SchemeGatewayAdapterTest {
    private val client = mockk<ClearingSimulatorClient>()
    private val adapter = SchemeGatewayAdapter(client).also { it.self = it }

    @Test
    fun `ACSC response maps to accepted=true and rawMt is populated`(): Unit = runBlocking {
        every { client.submitCreditTransfer(any()) } returns Uni.createFrom().item(pacs002(PaymentStatus.ACSC))

        val outcome = adapter.submit(message())

        assertThat(outcome.accepted).isTrue()
        assertThat(outcome.rawMt).isNotBlank()
    }

    @Test
    fun `RJCT with RC01 maps to accepted=false and rawMt is still populated`(): Unit = runBlocking {
        every { client.submitCreditTransfer(any()) } returns Uni.createFrom().item(pacs002(PaymentStatus.RJCT, "RC01"))

        val outcome = adapter.submit(message())

        assertThat(outcome.accepted).isFalse()
        assertThat(outcome.reasonCode).isEqualTo("RC01")
        assertThat(outcome.rawMt).isNotBlank()
    }

    @Test
    fun `gateway failure wraps in SchemeGatewayUnavailableException`() {
        every { client.submitCreditTransfer(any()) } returns Uni.createFrom().failure(RuntimeException("timeout"))

        assertThatThrownBy { runBlocking { adapter.submit(message()) } }
            .isInstanceOf(SchemeGatewayUnavailableException::class.java)
            .extracting("requestLeftThisProcess")
            .isEqualTo(true)
        io.mockk.verify(exactly = 1) { client.submitCreditTransfer(any()) }
    }

    @Test
    fun `a timeout is treated as a submission that may already have left`() {
        every { client.submitCreditTransfer(any()) } returns
            Uni.createFrom().failure(java.util.concurrent.TimeoutException("scheme timed out"))

        assertThatThrownBy { runBlocking { adapter.submit(message()) } }
            .isInstanceOf(SchemeGatewayUnavailableException::class.java)
            .extracting("requestLeftThisProcess")
            .isEqualTo(true)
        io.mockk.verify(exactly = 1) { client.submitCreditTransfer(any()) }
        val submit = SchemeGatewayAdapter::class.java.declaredMethods.single { it.name == "submitWithResilience" }
        assertThat(submit.getAnnotation(org.eclipse.microprofile.faulttolerance.Retry::class.java)).isNull()
    }

    @Test
    fun `a refused connection proves the submission never left`() {
        every { client.submitCreditTransfer(any()) } returns
            Uni.createFrom().failure(java.net.ConnectException("connection refused"))

        assertThatThrownBy { runBlocking { adapter.submit(message()) } }
            .isInstanceOf(SchemeGatewayUnavailableException::class.java)
            .extracting("requestLeftThisProcess")
            .isEqualTo(false)
    }

    @Test
    fun `a missing orderingCustomer account or name fails closed instead of crashing`() {
        // Both are legitimately nullable on SwiftMessage (no validate() requirement), but an
        // empty IBAN/name violates the pacs.008 XSD. No retry can heal it, so it is its own failure.
        assertThatThrownBy {
            runBlocking { adapter.submit(message(orderingCustomerAccount = null, orderingCustomerName = null)) }
        }.isInstanceOf(SchemeMessageInvalidException::class.java)
        io.mockk.verify(exactly = 0) { client.submitCreditTransfer(any()) }
    }

    @Test
    fun `an exception while building is not a verdict on the message`() {
        val broken = mockk<SwiftMessage>()
        every { broken.id } returns UUID.randomUUID()
        every { broken.valueDate } returns "20260527"
        every { broken.chargeCode } throws IllegalArgumentException("fault of this service")
        assertThatThrownBy { runBlocking { adapter.submit(broken) } }
            .isInstanceOf(SchemeMessageCheckFailedException::class.java)
        io.mockk.verify(exactly = 0) { client.submitCreditTransfer(any()) }
    }

    @Test
    fun `OUR charge code maps to pacs008 with DEBT ChargeBearer`(): Unit = runBlocking {
        every { client.submitCreditTransfer(any()) } answers { call ->
            val xml = call.invocation.args[0] as String
            assertThat(xml).contains("<ChrgBr>DEBT</ChrgBr>")
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC))
        }

        adapter.submit(message(chargeCode = "OUR"))
    }

    @Test
    fun `SHA charge code maps to SHAR`(): Unit = runBlocking {
        every { client.submitCreditTransfer(any()) } answers { call ->
            val xml = call.invocation.args[0] as String
            assertThat(xml).contains("<ChrgBr>SHAR</ChrgBr>")
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC))
        }

        adapter.submit(message(chargeCode = "SHA"))
    }

    /**
     * #11604: the pacs.008 `IntrBkSttlmAmt` is the message's Money at the currency's OWN minor
     * unit. Main shifted every currency by a fixed two places, so 1000 JPY minor units (= 1000 yen)
     * went out as `10.00` JPY and 1500 KWD fils (= 1.500 dinar) as `15.00` KWD.
     */
    @ParameterizedTest(name = "{0} {1} -> IntrBkSttlmAmt {2}")
    @CsvSource(
        "10000, EUR, 100.00",
        "1000, JPY, 1000",
        "1500, KWD, 1.500",
        "1500, BHD, 1.500",
    )
    fun `pacs008 settlement amount uses the currency's own minor unit`(
        minorUnits: Long,
        currency: String,
        wire: String,
    ): Unit = runBlocking {
        var xml = ""
        every { client.submitCreditTransfer(any()) } answers { call ->
            xml = call.invocation.args[0] as String
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC))
        }

        val outcome = adapter.submit(message(minorUnits = minorUnits, currency = currency))

        assertThat(outcome.accepted).isTrue()
        assertThat(xml).contains("""<IntrBkSttlmAmt Ccy="$currency">$wire</IntrBkSttlmAmt>""")
        assertThat(outcome.rawMt).isEqualTo(xml)
    }

    private fun message(
        chargeCode: String = "SHA",
        orderingCustomerAccount: String? = "DE89370400440532013000",
        orderingCustomerName: String? = "Alice",
        minorUnits: Long = 100_00L,
        currency: String = "EUR",
    ) = SwiftMessage(
        id = UUID.fromString("55555555-5555-5555-5555-555555555555"),
        idempotencyKey = "test", messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH", receiverBic = "IJKLMNOP",
        transactionReference = "TRX-001", relatedReference = null,
        valueDate = "20260622", amount = SwiftMessage.moneyOfMinorUnits(minorUnits, currency),
        orderingCustomerAccount = orderingCustomerAccount, orderingCustomerAccountId = null,
        orderingCustomerName = orderingCustomerName,
        beneficiaryAccount = "GB33BUKB20201555555555", beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1", chargeCode = chargeCode,
        priority = SwiftPriority.NORMAL, status = SwiftStatus.VALIDATED,
        rawMt = null, ackReceivedAt = null, rejectionReason = null,
        createdAt = Instant.now(), updatedAt = Instant.now(),
    )

    private fun pacs002(status: PaymentStatus, reason: String? = null): String = Pacs002Builder().build(
        PaymentStatusReport(
            messageId = "SIM-STS-1",
            creationDateTime = OffsetDateTime.now(ZoneOffset.UTC),
            originalEndToEndId = "TRX-001",
            originalTransactionId = null,
            status = status,
            reasonCode = reason,
            additionalInfo = null,
        ),
    )
}
