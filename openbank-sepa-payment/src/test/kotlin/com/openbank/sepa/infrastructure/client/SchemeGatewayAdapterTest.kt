// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.openbank.libs.domain.money.Money
import com.openbank.libs.iso20022.Pacs002Builder
import com.openbank.libs.iso20022.Pacs008Reader
import com.openbank.libs.iso20022.PaymentStatus
import com.openbank.libs.iso20022.PaymentStatusReport
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.oidc.client.OidcClient
import io.quarkus.oidc.client.Tokens
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.ProcessingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeoutException

class SchemeGatewayAdapterTest {
    private val client = mockk<ClearingSimulatorClient>()
    private val oidcClient = mockk<OidcClient> {
        every { tokens } returns Uni.createFrom().item(mockk<Tokens> { every { accessToken } returns "test-token" })
    }
    private val oidcClientInstance = mockk<Instance<OidcClient>> { every { get() } returns oidcClient }
    private val adapter = SchemeGatewayAdapter(client, ownBankBic = "OPBKCZ22", oidcClient = oidcClientInstance)
        .also { it.self = it }

    private val paymentId = UUID.randomUUID()
    private val messageId = paymentId.toString().replace("-", "")

    private fun payment(creditorBic: String? = "BNPAFRPPXXX", id: UUID = paymentId) = SepaPayment(
        id = id,
        idempotencyKey = "idem-1",
        type = SepaPaymentType.SCT,
        status = SepaPaymentStatus.VALIDATED,
        debtorAccountId = UUID.randomUUID(),
        debtorIban = "DE89370400440532013000",
        debtorName = "Alice Debtor",
        creditorIban = "FR1420041010050500013M02606",
        creditorName = "Bob Creditor",
        creditorBic = creditorBic,
        amount = Money.of(BigDecimal("12.34"), "EUR"),
        remittanceInfo = "Invoice 1",
        endToEndId = "E2E-0001",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = Instant.now(),
        completedAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private fun pacs002(
        status: PaymentStatus,
        reason: String? = null,
        originalEndToEndId: String? = "E2E-0001",
        originalMessageId: String? = messageId,
        originalMessageNameId: String = "pacs.008.001.08",
    ): String = Pacs002Builder().build(
        PaymentStatusReport(
            messageId = "SIM-STS-1",
            creationDateTime = OffsetDateTime.now(ZoneOffset.UTC),
            originalEndToEndId = originalEndToEndId,
            originalTransactionId = null,
            status = status,
            reasonCode = reason,
            additionalInfo = null,
            originalMessageId = originalMessageId,
            originalMessageNameId = originalMessageNameId,
        ),
    )

    @Test
    fun `an ACSC response is accepted`() {
        every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().item(pacs002(PaymentStatus.ACSC))
        runBlocking {
            val outcome = adapter.submit(payment())
            assertThat(outcome.accepted).isTrue()
            assertThat(outcome.reasonCode).isNull()
        }
    }

    @Test
    fun `an RJCT response is rejected with its reason code`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.RJCT, reason = "AC04"))
        runBlocking {
            val outcome = adapter.submit(payment())
            assertThat(outcome.accepted).isFalse()
            assertThat(outcome.reasonCode).isEqualTo("AC04")
        }
    }

    @Test
    fun `a missing creditor BIC is rejected RC01 without calling the gateway`() {
        runBlocking {
            val outcome = adapter.submit(payment(creditorBic = null))
            assertThat(outcome.accepted).isFalse()
            assertThat(outcome.reasonCode).isEqualTo("RC01")
        }
    }

    @Test
    fun `a gateway failure fails closed`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().failure(RuntimeException("connection refused"))
        assertThatThrownBy { runBlocking { adapter.submit(payment()) } }
            .isInstanceOf(SchemeGatewayUnavailableException::class.java)
    }

    @Test
    fun `an unparseable pacs_002 response fails closed`() {
        every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().item("<not-a-pacs002/>")
        assertThatThrownBy { runBlocking { adapter.submit(payment()) } }
            .isInstanceOf(SchemeGatewayUnavailableException::class.java)
    }

    @Test
    fun `an answer that is not final is held as possibly sent and is not a rejection`() {
        for (status in listOf(PaymentStatus.RCVD, PaymentStatus.ACSP)) {
            every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().item(pacs002(status))
            assertThat(failure().requestLeftThisProcess).describedAs("$status").isTrue()
        }
    }

    @Test
    fun `an answer without the submitted end to end id is held as possibly sent`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC, originalEndToEndId = null))

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `an answer for another transfer is held as possibly sent`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.RJCT, reason = "AC04", originalEndToEndId = "OTHER-PAYMENT"))

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `a legacy answer without original message id is held as possibly sent`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC, originalMessageId = null))

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `a correlated ACSC with an invalid schema is held as possibly sent`() {
        val invalid = pacs002(PaymentStatus.ACSC).replace("SIM-STS-1", "x".repeat(36))
        every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().item(invalid)

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `a report referring to the wrong original message type is held as possibly sent`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC, originalMessageNameId = "pacs.009.001.08"))

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `different payments sharing an end to end id send distinct message ids and reject a replayed answer`() {
        val first = payment()
        val second = payment(id = UUID.randomUUID())
        val sent = mutableListOf<String>()
        every { client.submitCreditTransfer(any(), capture(sent)) } returns
            Uni.createFrom().item(pacs002(PaymentStatus.ACSC))

        assertThat(runBlocking { adapter.submit(first) }.accepted).isTrue()
        assertThat(failure(second).requestLeftThisProcess).isTrue()

        val messages = sent.map(Pacs008Reader()::read)
        assertThat(messages.map { it.endToEndId }).containsOnly(first.endToEndId)
        assertThat(messages.map { it.messageId }).containsExactly(
            first.id.toString().replace("-", ""),
            second.id.toString().replace("-", ""),
        )
        verify(exactly = 2) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `a batch answer with two transaction statuses is held as possibly sent`() {
        val single = pacs002(PaymentStatus.ACSC)
        val transaction = single.substringAfter("<TxInfAndSts>").substringBefore("</TxInfAndSts>")
        val batch = single.replace("</TxInfAndSts>", "</TxInfAndSts><TxInfAndSts>$transaction</TxInfAndSts>")
        every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().item(batch)

        assertThat(failure().requestLeftThisProcess).isTrue()
        verify(exactly = 1) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `only a failure to connect proves that nothing was sent`() {
        val cases = mapOf(
            ProcessingException(ConnectException("refused")) to false,
            ProcessingException(UnknownHostException("scheme")) to false,
            ProcessingException(SocketException("reset")) to true,
            TimeoutException("no answer") to true,
            RuntimeException("connection refused") to true,
        )
        for ((cause, mayHaveLeft) in cases) {
            every { client.submitCreditTransfer(any(), any()) } returns Uni.createFrom().failure(cause)
            assertThat(failure().requestLeftThisProcess).describedAs("$cause").isEqualTo(mayHaveLeft)
        }
    }

    @Test
    fun `a missing creditor BIC is marked as not transmitted`() {
        assertThat(runBlocking { adapter.submit(payment(creditorBic = null)) }.transmitted).isFalse()
    }

    @Test
    fun `an attempt abandoned before it sent cannot send later`() {
        val transmission = SchemeTransmission()
        assertThat(transmission.closeUnsent()).isTrue()

        assertThatThrownBy { runBlocking { adapter.submitWithResilience("<xml/>", transmission) } }
            .isInstanceOf(IllegalStateException::class.java)

        verify(exactly = 0) { client.submitCreditTransfer(any(), any()) }
    }

    @Test
    fun `an attempt that began sending cannot be closed as unsent`() {
        val transmission = SchemeTransmission()
        transmission.begin()
        assertThat(transmission.closeUnsent()).isFalse()
    }

    @Test
    fun `cancellation is passed on and not turned into a gateway failure`() {
        every { client.submitCreditTransfer(any(), any()) } returns
            Uni.createFrom().failure(CancellationException("stopping"))
        assertThatThrownBy { runBlocking { adapter.submit(payment()) } }
            .isInstanceOf(CancellationException::class.java)
    }

    private fun failure(payment: SepaPayment = payment()): SchemeGatewayUnavailableException =
        catchThrowableOfType(SchemeGatewayUnavailableException::class.java) {
            runBlocking { adapter.submit(payment) }
        }
}
