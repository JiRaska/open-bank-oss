// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.swift.application.port.`in`.SendSwiftCommand
import com.openbank.swift.application.port.`in`.SwiftUseCase
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.rest.SwiftResource
import com.openbank.swift.infrastructure.rest.dto.SendSwiftRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.quarkus.security.identity.SecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal
import java.time.Instant
import java.util.UUID

/** Who is told about a rejected payment, what they are told, and who may name the customer (#15724). */
class CustomerRejectionNoticeTest {
    private val mapper = ObjectMapper()
    private val party = UUID.randomUUID()

    /** The full list: a new cause fails here until someone decides whether the customer is told. */
    @Test
    fun `each cause has a decided answer`() {
        val told = CustomerRejection.entries.associateWith { cause ->
            customerRejectionNotice(mapper, message(party), cause) != null
        }
        assertThat(told).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                CustomerRejection.ACCOUNT_STANDING to true,
                CustomerRejection.NO_STANDING_ANSWER to true,
                CustomerRejection.SCHEME to true,
                CustomerRejection.MESSAGE_NOT_VALID to true,
                CustomerRejection.SCREENING to false,
                CustomerRejection.OPERATOR to false,
            ),
        )
    }

    @Test
    fun `a message without a known customer sends no notice`() {
        val notices = CustomerRejection.entries.mapNotNull { customerRejectionNotice(mapper, message(null), it) }
        assertThat(notices).isEmpty()
    }

    @Test
    fun `every notice is the same request, keyed by the message, without the stored reason`() {
        val message = message(party)
        // The publisher routes on the constant.
        assertThat(customerRejectionNotice(mapper, message, CustomerRejection.SCHEME)?.eventType)
            .isEqualTo(CUSTOMER_NOTICE_EVENT_TYPE)
        val payloads = CustomerRejection.entries.mapNotNull { customerRejectionNotice(mapper, message, it)?.payload }
        assertThat(payloads.toSet()).hasSize(1)
        assertThat(payloads.first()).doesNotContain(message.rejectionReason)
        val request = mapper.readTree(payloads.first())
        assertThat(request.path("partyId").asText()).isEqualTo(party.toString())
        assertThat(request.path("template").asText()).isEqualTo("TRANSACTION_FAILED")
        assertThat(request.path("deduplicationKey").asText()).isEqualTo(message.id.toString())
        assertThat(request.path("variables").path("amount").asText()).isEqualTo("100")
        assertThat(request.path("variables").path("currency").asText()).isEqualTo("JPY")
        assertThat(request.path("variables").path("reason").asText()).isEqualTo("we could not complete it")
    }

    @Test
    fun `only customer-edge's own service account may name the customer`() {
        assertThat(storedPartyFor(token("openbank-edge", "service-account-openbank-edge"))).isEqualTo(party)

        listOf(
            token("openbank-services", "service-account-openbank-services"),
            token("openbank-services", "service-account-openbank-edge"),
            token("openbank-edge", "someone"),
            Principal { "service-account-openbank-edge" },
        ).forEach { assertThat(storedPartyFor(it)).isNull() }
    }

    @Test
    fun `an unreadable customer header from customer-edge is ignored, not an error`() {
        assertThat(storedPartyFor(token("openbank-edge", "service-account-openbank-edge"), "not-a-uuid")).isNull()
    }

    private fun storedPartyFor(caller: Principal, header: String = party.toString()): UUID? = runBlocking {
        val command = slot<SendSwiftCommand>()
        val useCase = mockk<SwiftUseCase> { coEvery { send(capture(command)) } returns message(null) }
        val identity = mockk<SecurityIdentity> {
            every { principal } returns caller
            every { isAnonymous } returns false
        }
        val customerContext = CustomerContextResolver(identity, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
        SwiftResource(useCase, identity, customerContext).send(request(), header)
        command.captured.customerPartyId
    }

    private fun token(client: String, username: String) = mockk<JsonWebToken> {
        every { name } returns username
        every { subject } returns "subject"
        every { getClaim<Any?>(any<String>()) } answers {
            when (firstArg<String>()) {
                "azp" -> client
                "preferred_username" -> username
                else -> null
            }
        }
    }

    private fun request() = SendSwiftRequest(
        idempotencyKey = "k", messageType = SwiftMessageType.MT103, senderBic = "OPBKCZPP", receiverBic = "DEUTDEFF",
        transactionReference = "T", relatedReference = null, valueDate = "20260105", currency = "JPY",
        amountMinorUnits = 100.toBigDecimal(), orderingCustomerAccount = null,
        orderingCustomerAccountId = UUID.randomUUID(), orderingCustomerName = null,
        beneficiaryAccount = "GB33BUKB20201555555555", beneficiaryName = "Bob", remittanceInfo = null,
    )

    private fun message(customer: UUID?) = SwiftMessage(
        id = UUID.randomUUID(), idempotencyKey = "k", messageType = SwiftMessageType.MT103, senderBic = "OPBKCZPP",
        receiverBic = "DEUTDEFF", transactionReference = "T", relatedReference = null, valueDate = "20260105",
        amount = SwiftMessage.moneyOfMinorUnits(100, "JPY"), orderingCustomerAccount = null,
        orderingCustomerAccountId = UUID.randomUUID(), orderingCustomerName = null,
        beneficiaryAccount = "GB33BUKB20201555555555", beneficiaryName = "Bob", remittanceInfo = null,
        chargeCode = "SHA", priority = SwiftPriority.NORMAL, status = SwiftStatus.REJECTED, rawMt = null,
        ackReceivedAt = null, rejectionReason = "internal reason", createdAt = Instant.parse("2026-01-05T12:00:00Z"),
        updatedAt = Instant.parse("2026-01-05T12:00:00Z"), customerPartyId = customer,
    )
}
