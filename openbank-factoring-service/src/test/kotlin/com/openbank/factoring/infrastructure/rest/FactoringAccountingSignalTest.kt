// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.InMemoryFactoringStore
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Money
import io.quarkus.security.identity.SecurityIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import java.math.BigDecimal
import java.security.Principal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

class FactoringAccountingSignalTest {
    private val store = InMemoryFactoringStore()
    private val service = FactoringService(store, Clock.systemUTC(), true)
    private val signals = mutableListOf<Pair<String, String>>()
    private val workflow = object : FactoringWorkflowPort {
        override fun stateEntered(receivableId: String, state: String) = Unit
        override fun accountingRequested(receivableId: String, operationId: String) {
            signals += receivableId to operationId
        }
    }
    private val identity = mock(SecurityIdentity::class.java).apply {
        org.mockito.Mockito.`when`(principal).thenReturn(Principal { "operator" })
    }
    private val resource = FactoringResource(service, workflow).apply { securityIdentity = identity }

    @Test
    fun `a recorded funding replay does not start or signal another workflow run`() {
        val invoiceId = approvedInvoiceId()
        resource.fund(invoiceId, "funding")
        assertEquals(listOf(invoiceId to invoiceId), signals)
        service.completeAccounting(invoiceId, UUID.randomUUID().toString(), UUID.randomUUID().toString())

        resource.fund(invoiceId, "funding")

        assertEquals(listOf(invoiceId to invoiceId), signals)
    }

    @Test
    fun `a retry key replay after another refusal cannot signal the stopped operation`() {
        val invoiceId = approvedInvoiceId()
        resource.fund(invoiceId, "funding")
        service.failAccounting(invoiceId, "first refusal")

        // The operator does not receive the response to this retry request.
        resource.retryAccounting(invoiceId, "retry")
        assertEquals(AccountingStatus.PENDING, service.accounting(invoiceId)?.status)
        assertEquals(listOf(invoiceId to invoiceId, invoiceId to invoiceId), signals)
        service.failAccounting(invoiceId, "second refusal")
        val stopped = service.accounting(invoiceId)

        // Replaying the same command returns the latest resource; it is not a new operator retry.
        resource.retryAccounting(invoiceId, "retry")

        assertEquals(stopped, service.accounting(invoiceId))
        assertEquals(AccountingStatus.FAILED, service.accounting(invoiceId)?.status)
        assertEquals(listOf(invoiceId to invoiceId, invoiceId to invoiceId), signals)

        resource.retryAccounting(invoiceId, "new-operator-retry")
        assertEquals(AccountingStatus.PENDING, service.accounting(invoiceId)?.status)
        assertEquals(3, signals.size)
    }

    private fun approvedInvoiceId(): String {
        val facility = service.createFacility(
            "seller",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal.ZERO,
            "facility",
            "alice",
        )
        service.setDebtorLimit("12345678", Money.czk("100000"), "limit", "alice")
        val invoice = service.submitReceivable(
            facility.id,
            "12345678",
            "INV-REPLAY",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "submit",
            "alice",
        )
        service.verify(invoice.id, "alice", "verify")
        service.approve(invoice.id, "bob", "approve")

        return invoice.id
    }
}
