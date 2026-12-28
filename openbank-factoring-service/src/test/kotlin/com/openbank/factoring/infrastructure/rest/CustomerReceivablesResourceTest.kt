// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.port.out.Page
import com.openbank.factoring.infrastructure.persistence.CustomerFactoringEstimate
import com.openbank.factoring.infrastructure.persistence.CustomerReceivable
import com.openbank.factoring.infrastructure.persistence.CustomerReceivablesQuery
import com.openbank.factoring.infrastructure.persistence.ReceivableEntity
import com.openbank.libs.authz.CustomerContextResolver
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.enterprise.inject.Instance
import jakarta.persistence.EntityManager
import jakarta.persistence.TypedQuery
import jakarta.ws.rs.ForbiddenException
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class CustomerReceivablesResourceTest {
    private val business = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val parties = listOf(business.toString())
    private val actors = listOf(actor.toString())
    private val query = mockk<CustomerReceivablesQuery>()
    private val authority = mockk<Instance<FactoringReadMandate>>()

    private fun resource(
        client: String = "openbank-edge",
        username: String = "service-account-openbank-edge",
    ): CustomerReceivablesResource {
        val token = mockk<JsonWebToken> {
            every { name } returns username
            every { subject } returns "synthetic-client"
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("preferred_username") } returns username
        }
        val identity = QuarkusSecurityIdentity.builder().setPrincipal(token).build()
        val customers = CustomerContextResolver(identity, "openbank-edge", true)
        return CustomerReceivablesResource(identity, customers, authority, query)
    }

    @Test
    fun `a customer header or staff username does not establish a trusted client or seller binding`() {
        every { authority.isResolvable } returns false
        assertThrows<ForbiddenException> { resource().list(parties, actors, emptyList()) }
        every { authority.isResolvable } returns true
        every { authority.get() } returns FactoringReadMandate { _, _ -> null }
        assertThrows<ForbiddenException> { resource().list(parties, actors, emptyList()) }
        assertThrows<ForbiddenException> { resource("other-client").list(parties, actors, emptyList()) }
        assertThrows<ForbiddenException> { resource(username = "staff").list(parties, actors, emptyList()) }
        assertThrows<ForbiddenException> { resource().list(parties, parties, emptyList()) }
        assertThrows<ForbiddenException> { resource().list(null, actors, emptyList()) }
        assertThrows<ForbiddenException> { resource().list(parties + parties, actors, emptyList()) }
        assertThrows<ForbiddenException> { resource().list(parties, emptyList(), emptyList()) }
        verify(exactly = 0) { query.page(any(), any(), any()) }
    }

    @Test
    fun `only the seller returned by the independent mandate lookup is used`() {
        every { authority.isResolvable } returns true
        every { authority.get() } returns FactoringReadMandate { human, company ->
            if (human == actor && business == company) {
                VerifiedSellerFacility("verified-facility", "verified-seller")
            } else {
                null
            }
        }
        every { query.page("verified-facility", "verified-seller", 20) } returns
            Page<CustomerReceivable>(emptyList(), false)
        val result = resource().list(parties, actors, listOf("20"))
        assertEquals(200, result.status)
        assertTrue(result.getHeaderString("Cache-Control").contains("no-store"))
        verify(exactly = 1) { query.page("verified-facility", "verified-seller", 20) }
        assertThrows<ForbiddenException> { resource().list(listOf(UUID.randomUUID().toString()), actors, emptyList()) }
    }

    @Test
    fun `the estimate requires a trusted edge and the same independent facility mandate`() {
        every { authority.isResolvable } returns false
        assertThrows<ForbiddenException> { resource().estimate(parties, actors, "invoice-1") }
        every { authority.isResolvable } returns true
        every { authority.get() } returns FactoringReadMandate { human, seller ->
            if (human == actor && seller == business) {
                VerifiedSellerFacility("verified-facility", "verified-seller")
            } else {
                null
            }
        }
        assertThrows<ForbiddenException> { resource("other-client").estimate(parties, actors, "invoice-1") }
        assertThrows<ForbiddenException> { resource().estimate(null, actors, "invoice-1") }
        assertThrows<ForbiddenException> { resource().estimate(parties + parties, actors, "invoice-1") }
        assertThrows<ForbiddenException> { resource().estimate(parties, actors + actors, "invoice-1") }
        assertThrows<ForbiddenException> { resource().estimate(parties, parties, "invoice-1") }
        assertThrows<ForbiddenException> {
            resource().estimate(listOf(UUID.randomUUID().toString()), actors, "invoice-1")
        }
        verify(exactly = 0) { query.estimate(any(), any(), any()) }
    }

    @Test
    fun `invoices outside the verified facility are indistinguishable from missing invoices`() {
        every { authority.isResolvable } returns true
        every { authority.get() } returns FactoringReadMandate { _, _ ->
            VerifiedSellerFacility("verified-facility", "verified-seller")
        }
        val price = CustomerFactoringEstimate(true, "90000.00", "1200.00", "8800.00")
        every { query.estimate("verified-facility", "verified-seller", any()) } returnsMany listOf(null, null, price)
        val endpoint = resource()
        for (id in listOf("another-seller", "unknown-id")) {
            val result = endpoint.estimate(parties, actors, id)
            assertEquals(404, result.status)
            assertEquals(null, result.entity)
            assertTrue(result.getHeaderString("Cache-Control").contains("no-store"))
        }
        val own = endpoint.estimate(parties, actors, "invoice-1")
        assertEquals(200, own.status)
        assertEquals(price, own.entity)
    }

    @Test
    fun `a next page must be in range even when the seller has additional invoices`() {
        val em = mockk<EntityManager>()
        val rows = mockk<TypedQuery<ReceivableEntity>>()
        every { em.createQuery(any<String>(), ReceivableEntity::class.java) } returns rows
        every { rows.setParameter("facility", "approved-facility") } returns rows
        every { rows.setParameter("seller", "approved-seller") } returns rows
        every { rows.setFirstResult(any()) } returns rows
        every { rows.setMaxResults(21) } returns rows
        every { rows.resultList } returns List(21) { ReceivableEntity() }
        val read = CustomerReceivablesQuery(em)
        assertTrue(read.page("approved-facility", "approved-seller", 99_980).hasMore)
        assertFalse(read.page("approved-facility", "approved-seller", 99_981).hasMore)
        assertFalse(read.page("approved-facility", "approved-seller", 100_000).hasMore)
        assertThrows<IllegalArgumentException> { read.page("approved-facility", "approved-seller", 100_001) }
    }

    @Test
    fun `both ownership predicates precede pagination and projection removes internal references`() {
        val em = mockk<EntityManager>()
        val rows = mockk<TypedQuery<ReceivableEntity>>()
        val seller = "verified-seller"
        every {
            em.createQuery(
                match<String> {
                    it.contains("f.id = :facility AND r.sellerId = :seller AND f.sellerId = :seller") &&
                        it.contains("r.facilityId = f.id") &&
                        it.endsWith("ORDER BY r.dueDate, r.id")
                },
                ReceivableEntity::class.java,
            )
        } returns rows
        every { rows.setParameter("facility", "verified-facility") } returns rows
        every { rows.setParameter("seller", seller) } returns rows
        every { rows.setFirstResult(20) } returns rows
        every { rows.setMaxResults(21) } returns rows
        val invoices = List(21) {
            ReceivableEntity(
                id = "invoice-$it",
                invoiceNumber = "INV-$it",
                originalValue = BigDecimal("1000.20"),
                fundedAmount = BigDecimal("0.00"),
                dueDate = LocalDate.parse("2027-01-31"),
                sellerId = seller,
                verifiedBy = "staff",
            )
        }
        every { rows.resultList } returnsMany listOf(invoices, invoices.take(20))
        val read = CustomerReceivablesQuery(em)
        val first = read.page("verified-facility", seller, 20)
        assertEquals(20, first.items.size)
        assertTrue(first.hasMore)
        assertEquals(
            CustomerReceivable("invoice-0", "INV-0", "2027-01-31", "1000.20", "0.00", "SUBMITTED", "CZK"),
            first.items.first(),
        )
        assertFalse(read.page("verified-facility", seller, 20).hasMore)
        invoices.first().status = "STAFF_ESCALATION"
        assertThrows<IllegalStateException> { read.page("verified-facility", seller, 20) }
    }
}
