// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.InMemoryFactoringStore
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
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

        resource.fund(invoice.id, "funding")
        assertEquals(listOf(invoice.id to invoice.id), signals)
        service.completeAccounting(invoice.id, UUID.randomUUID().toString(), UUID.randomUUID().toString())

        resource.fund(invoice.id, "funding")

        assertEquals(listOf(invoice.id to invoice.id), signals)
    }
}
