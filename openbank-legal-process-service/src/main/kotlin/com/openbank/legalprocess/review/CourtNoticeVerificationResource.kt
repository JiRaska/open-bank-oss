// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.review

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/** Machine query over evidence already reviewed by legal intake; it returns no evidence content. */
@Path("/api/v1/internal/court-notice-verification")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_API")
internal class CourtNoticeVerificationResource(
    private val review: PostgresInboxReview,
    private val identity: SecurityIdentity,
) {
    @GET
    @Authorize(action = "legal.court-notice.verify")
    fun verify(
        @QueryParam("sourceMessageId") sourceMessageId: String?,
        @QueryParam("courtReference") courtReference: String?,
        @QueryParam("debtorPartyId") debtorPartyId: UUID?,
    ): Response {
        if (sourceMessageId.isNullOrBlank() || courtReference.isNullOrBlank() || debtorPartyId == null) {
            throw BadRequestException()
        }
        val subject = identity.principal.name
        if (!ServiceAccountIdentity.isPrincipal(identity, ACCOUNT_SERVICE_PRINCIPAL) || subject.isBlank()) {
            throw ForbiddenException()
        }
        val result = review.courtNoticeVerification(sourceMessageId, courtReference, debtorPartyId, subject)
        return Response.ok(
            mapOf(
                "verification" to result.verification,
                "evidenceVersion" to result.evidenceVersion,
            ),
        )
            .header("Cache-Control", "no-store")
            .header("X-Content-Type-Options", "nosniff")
            .build()
    }

    private companion object {
        const val ACCOUNT_SERVICE_PRINCIPAL = "service-account-openbank-account"
    }
}
