// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.client

import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Vetoed
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class LegalProcessCourtNoticeAdapterTest {
    private val debtor = UUID.randomUUID()
    private val evidenceVersion = "v1:${"0".repeat(64)}"

    @Test
    fun `only an exact verified response with an evidence version verifies the requested notice`(): Unit = runBlocking {
        val client = FakeLegalProcessRestClient(
            Uni.createFrom().item(CourtNoticeVerificationDto("VERIFIED", evidenceVersion)),
        )

        val result = LegalProcessCourtNoticeAdapter(client).verify("message-1", "REF-1", debtor)

        assertEquals(NoticeVerification.VERIFIED, result.verification)
        assertEquals(evidenceVersion, result.evidenceVersion)
        assertEquals("message-1", client.sourceMessageId)
        assertEquals("REF-1", client.courtReference)
        assertEquals(debtor, client.debtorPartyId)
    }

    @Test
    fun `unknown blank and unverified responses stay unverified`(): Unit = runBlocking {
        listOf("UNVERIFIED", "verified", "TRUE", "", null).forEach { status ->
            val client =
                FakeLegalProcessRestClient(Uni.createFrom().item(CourtNoticeVerificationDto(status, evidenceVersion)))
            assertEquals(
                NoticeVerification.UNVERIFIED,
                LegalProcessCourtNoticeAdapter(client).verify("message-1", "REF-1", debtor).verification,
            )
        }
    }

    @Test
    fun `verified without a well formed evidence version fails closed`(): Unit = runBlocking {
        listOf(null, "", " ", "v1:short", "v2:${"0".repeat(64)}").forEach { version ->
            val client = FakeLegalProcessRestClient(
                Uni.createFrom().item(CourtNoticeVerificationDto("VERIFIED", version)),
            )
            assertEquals(
                NoticeVerification.UNVERIFIED,
                LegalProcessCourtNoticeAdapter(client).verify("message-1", "REF-1", debtor).verification,
            )
        }
    }

    @Test
    fun `http and transport failures stay unverified`(): Unit = runBlocking {
        listOf(WebApplicationException(503), ProcessingException("offline")).forEach { failure ->
            val client = FakeLegalProcessRestClient(Uni.createFrom().failure(failure))
            assertEquals(
                NoticeVerification.UNVERIFIED,
                LegalProcessCourtNoticeAdapter(client).verify("message-1", "REF-1", debtor).verification,
            )
        }
    }

    @Vetoed
    private class FakeLegalProcessRestClient(private val response: Uni<CourtNoticeVerificationDto>) :
        LegalProcessRestClient {
        var sourceMessageId: String? = null
        var courtReference: String? = null
        var debtorPartyId: UUID? = null

        override fun verify(sourceMessageId: String, courtReference: String, debtorPartyId: UUID) = response.also {
            this.sourceMessageId = sourceMessageId
            this.courtReference = courtReference
            this.debtorPartyId = debtorPartyId
        }
    }
}
