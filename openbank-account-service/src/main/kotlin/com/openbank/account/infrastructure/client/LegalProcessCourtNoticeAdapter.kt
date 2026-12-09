// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.account.application.port.out.CourtNoticeVerificationPort
import com.openbank.account.application.port.out.CourtNoticeVerificationResult
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/** The legal-process evidence query, using account's own M2M identity rather than an inbound user token. */
@RegisterRestClient(configKey = "legal-process-service")
@OidcClientFilter("m2m")
@RegisterProvider(SyntheticTaintClientFilter::class)
@Path("/api/v1/internal/court-notice-verification")
@Produces(MediaType.APPLICATION_JSON)
interface LegalProcessRestClient {
    @GET
    fun verify(
        @QueryParam("sourceMessageId") sourceMessageId: String,
        @QueryParam("courtReference") courtReference: String,
        @QueryParam("debtorPartyId") debtorPartyId: UUID,
    ): Uni<CourtNoticeVerificationDto>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class CourtNoticeVerificationDto(
    val verification: String? = null,
    val evidenceVersion: String? = null,
)

/** Every absence, ambiguity, unexpected response and client failure remains UNVERIFIED. */
@ApplicationScoped
class LegalProcessCourtNoticeAdapter(@RestClient private val client: LegalProcessRestClient) :
    CourtNoticeVerificationPort {
    override suspend fun verify(
        sourceMessageId: String,
        courtReference: String,
        debtorPartyId: UUID,
    ): CourtNoticeVerificationResult = try {
        val response = client.verify(sourceMessageId, courtReference, debtorPartyId).awaitSuspending()
        val evidenceVersion = response.evidenceVersion?.takeIf { EVIDENCE_VERSION.matches(it) }
        if (response.verification == NoticeVerification.VERIFIED.name && evidenceVersion != null) {
            CourtNoticeVerificationResult(NoticeVerification.VERIFIED, evidenceVersion)
        } else {
            CourtNoticeVerificationResult(NoticeVerification.UNVERIFIED)
        }
    } catch (_: WebApplicationException) {
        CourtNoticeVerificationResult(NoticeVerification.UNVERIFIED)
    } catch (_: ProcessingException) {
        CourtNoticeVerificationResult(NoticeVerification.UNVERIFIED)
    }
}

private val EVIDENCE_VERSION = Regex("^v1:[0-9a-f]{64}$")
