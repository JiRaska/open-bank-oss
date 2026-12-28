// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.libs.authz.Authorize
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/** Triage of an inbound request (legal-orders operating model, PR #17943). */
@Path("/api/v1/legal-inbox/{id}/classification")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_INTAKE, LEGAL_COUNSEL)
internal class LegalReceiptClassificationResource(private val store: PostgresReplyStore, private val http: ReplyHttp) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.receipt.classify", resource = "#id")
    fun classify(@PathParam("id") id: UUID, request: ClassificationRequest?): Response = http.handle {
        val actor = http.actor(RECEIPT_CLASSIFY, write = true)
        val restricted = request?.restricted ?: throw BadRequestException()
        val bases = request.allowedBases?.toSet() ?: throw BadRequestException()
        val classification = store.classify(id, actor, restricted, bases, request.reason.orEmpty())
        Response.status(Response.Status.CREATED).entity(classification)
    }
}
