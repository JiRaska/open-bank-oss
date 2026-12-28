// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.port.out.VerifiedCompany
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.ServiceUnavailableException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.UUID

class KybFactoringIdentityDirectoryTest {
    private val id = UUID.randomUUID()
    private val verified = VerifiedCompany(id, UUID.randomUUID(), "00000001", Instant.now(), 1)

    @Test
    fun `revocation takes effect on the next read with no cached exposure`() {
        var active = true
        val directory = directory {
            if (!active) throw NotFoundException()
            verified
        }
        assertEquals(verified, directory.resolve(id))
        active = false
        assertNull(directory.resolve(id))
    }

    @Test
    fun `wrong entity missing body denied access and outages all block the projection`() {
        assertThrows<ServiceUnavailableException> {
            directory { verified.copy(partyId = UUID.randomUUID()) }.resolve(id)
        }
        assertThrows<ServiceUnavailableException> { directory { null }.resolve(id) }
        assertThrows<ServiceUnavailableException> { directory { throw ForbiddenException() }.resolve(id) }
        assertThrows<ServiceUnavailableException> { directory { error("Offline") }.resolve(id) }
        assertThrows<ServiceUnavailableException> { directory { throw ProcessingException("Offline") }.resolve(id) }
    }

    private fun directory(read: () -> VerifiedCompany?) = KybFactoringIdentityDirectory(
        object : KybFactoringIdentityClient {
            override fun current(partyId: UUID): VerifiedCompany? {
                assertEquals(id, partyId)
                return read()
            }
        },
    )
}
