// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.libs.authz.Authorize
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * Replies to one receipt. A separate root resource because the inbox resource owns
 * `/api/v1/legal-inbox`, and JAX-RS matches the most specific root path first: a sub-path of it
 * declared on a broader root (`/api/v1`) is never reached.
 */
@Path("/api/v1/legal-inbox/{id}/replies")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal class LegalReceiptRepliesResource(private val store: PostgresReplyStore, private val http: ReplyHttp) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.reply.draft", resource = "#id")
    fun create(@PathParam("id") id: UUID, request: CreateReplyRequest?): Response = http.handle {
        val actor = http.actor(REPLY_DRAFT, write = true)
        val body = request ?: throw BadRequestException()
        val override = body.recipientOverride?.let {
            RecipientOverride(it.databoxId ?: throw BadRequestException(), it.reason.orEmpty())
        }
        Response.status(Response.Status.CREATED).entity(store.create(id, actor, body.toInput(), override))
    }

    @GET
    @Authorize(action = "legal.reply.browse", resource = "#id")
    fun list(@PathParam("id") id: UUID): Response = http.handle {
        Response.ok(store.forReceipt(id, http.actor(REPLY_READ)))
    }
}
