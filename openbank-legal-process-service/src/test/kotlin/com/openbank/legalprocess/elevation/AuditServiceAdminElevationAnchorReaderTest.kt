// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.elevation

import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.core.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AuditServiceAdminElevationAnchorReaderTest {
    @Test
    fun `404 means no external head and every other failure fails closed`() {
        assertNull(reader(Response.status(404).build()).head())
        assertThrows(IllegalStateException::class.java) { reader(Response.status(503).build()).head() }
        assertThrows(ProcessingException::class.java) {
            reader(Response.ok().build()).head()
        }
    }

    @Test
    fun `successful response returns the exact external head`() {
        val expected = AdminElevationAnchor(7, "a".repeat(64))
        assertEquals(expected, reader(Response.ok(expected).build()).head())
    }

    private fun reader(response: Response) = AuditServiceAdminElevationAnchorReader(
        object : AdminElevationAnchorClient {
            override fun head(): Response = response
        },
    )
}
