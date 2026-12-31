// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.security

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import com.openbank.factoring.infrastructure.rest.VerifiedSellerFacility
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.ServiceUnavailableException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.Optional
import java.util.UUID

class ConfiguredFactoringReadMandateTest {
    private val actor = UUID.randomUUID()
    private val business = UUID.randomUUID()
    private val case = UUID.randomUUID()
    private val grant = "$actor:$business:facility-1:$case"
    private val company = VerifiedCompany(business, case, "00000001", Instant.EPOCH, 0)
    private val store = mockk<FactoringStore> {
        every { facility(any()) } returns null
        every { facility("facility-1") } returns mockk {
            every { id } returns "facility-1"
            every { sellerId } returns "seller-1"
        }
    }

    private fun mandate(
        grants: String?,
        directory: VerifiedCompanyDirectory = VerifiedCompanyDirectory { company },
    ) = ConfiguredFactoringReadMandate(Optional.ofNullable(grants), directory, store)

    @Test
    fun `a granted person reads the facility recorded by the bank`() {
        assertEquals(
            VerifiedSellerFacility("facility-1", "seller-1"),
            mandate(" $grant , ").authorizedFacility(actor, business),
        )
    }

    @Test
    fun `no grant, another person or another company reads nothing and never asks KYB`() {
        val directory = mockk<VerifiedCompanyDirectory>()
        assertNull(mandate(null, directory).authorizedFacility(actor, business))
        assertNull(mandate(grant, directory).authorizedFacility(UUID.randomUUID(), business))
        assertNull(mandate(grant, directory).authorizedFacility(actor, UUID.randomUUID()))
        assertNull(mandate(grant, directory).authorizedFacility(business, actor))
        verify(exactly = 0) { directory.resolve(any()) }
    }

    @Test
    fun `a grant ends when KYB withdraws the company or attests it under another case`() {
        assertNull(mandate(grant) { null }.authorizedFacility(actor, business))
        val reopened = company.copy(evidenceId = UUID.randomUUID())
        assertNull(mandate(grant) { reopened }.authorizedFacility(actor, business))
        val other = company.copy(partyId = UUID.randomUUID())
        assertNull(mandate(grant) { other }.authorizedFacility(actor, business))
        assertThrows<ServiceUnavailableException> {
            mandate(grant) { throw ServiceUnavailableException() }.authorizedFacility(actor, business)
        }
    }

    @Test
    fun `an unknown facility or two grants for one pair read nothing`() {
        assertNull(mandate("$actor:$business:missing:$case").authorizedFacility(actor, business))
        assertNull(mandate("$grant,$actor:$business:facility-2:$case").authorizedFacility(actor, business))
    }

    @Test
    fun `one malformed entry withdraws every grant`() {
        for (broken in listOf("x", "$actor:$business", "$actor:$business::$case", "$business:$business:f:$case")) {
            assertTrue(parseReadGrants("$grant,$broken").isEmpty(), broken)
        }
        assertEquals(1, parseReadGrants(grant).size)
    }
}
