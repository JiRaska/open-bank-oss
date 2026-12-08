// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.mcp.infrastructure.customer

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.Test

/** ADR-0400 D3: only a reason from the closed mandate vocabulary crosses into mcp-service. */
class RestPaymentProposalStoreMandateTest {
    private val client = mockk<PaymentProposalStoreClient>()
    private val store = RestPaymentProposalStore(client, ObjectMapper())

    private fun refusalFor(body: String, status: Int = 422): ProposalStoreRefusal {
        every { client.create(any(), any()) } throws
            WebApplicationException(Response.status(status).entity(body).build())
        return catchThrowableOfType(ProposalStoreRefusal::class.java) { store.create("k", mockk(relaxed = true)) }
    }

    @Test
    fun `a closed mandate reason is carried`() {
        val refusal = refusalFor(
            """{"code":"PROPOSAL_MANDATE_REFUSED",""" +
                """"violations":[{"field":"mandate","message":"x","code":"PERIOD_LIMIT"}]}""",
        )
        assertThat(refusal.status).isEqualTo(422)
        assertThat(refusal.code).isEqualTo("PROPOSAL_MANDATE_REFUSED")
        assertThat(refusal.mandateReason).isEqualTo("PERIOD_LIMIT")
    }

    @Test
    fun `any other reason text is dropped, never relayed`() {
        val refusal = refusalFor(
            """{"code":"PROPOSAL_MANDATE_REFUSED",""" +
                """"violations":[{"field":"mandate","message":"x","code":"limit 2000 CZK, 150 left"}]}""",
        )
        assertThat(refusal.mandateReason).isNull()
    }

    @Test
    fun `a 503 MANDATE_CHECK_UNAVAILABLE is a defined refusal, any other 503 stays a transport failure`() {
        val refusal = refusalFor("""{"code":"MANDATE_CHECK_UNAVAILABLE"}""", status = 503)
        assertThat(refusal.status).isEqualTo(503)
        assertThat(refusal.code).isEqualTo("MANDATE_CHECK_UNAVAILABLE")
        every { client.create(any(), any()) } throws
            WebApplicationException(Response.status(503).entity("""{"code":"SOMETHING_ELSE"}""").build())
        assertThat(catchThrowable { store.create("k", mockk(relaxed = true)) })
            .isInstanceOf(WebApplicationException::class.java)
            .isNotInstanceOf(ProposalStoreRefusal::class.java)
    }
}
