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
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

@Path("/api/v1/legal-replies")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal class LegalReplyResource(private val store: PostgresReplyStore, private val http: ReplyHttp) {
    @GET
    @Authorize(action = "legal.reply.browse")
    fun queue(@QueryParam("offset") @DefaultValue("0") offset: Int): Response = http.handle {
        if (offset < 0) throw BadRequestException()
        val rows = store.openQueue(http.actor(REPLY_READ), offset)
        Response.ok(ReplyPage(rows.take(PAGE_SIZE), rows.size > PAGE_SIZE))
    }

    @GET
    @Path("/{replyId}")
    @Authorize(action = "legal.reply.inspect", resource = "#replyId")
    fun detail(@PathParam("replyId") replyId: UUID): Response = http.handle {
        Response.ok(store.detail(replyId, http.actor(REPLY_READ)))
    }

    @GET
    @Path("/{replyId}/attachments/{position}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @Authorize(action = "legal.reply.attachment.download", resource = "#replyId")
    fun attachment(@PathParam("replyId") replyId: UUID, @PathParam("position") position: Int): Response = http.handle {
        val (meta, bytes) = store.attachment(replyId, position, http.actor(REPLY_READ))
        val extension = meta.fileName.substringAfterLast('.')
        Response.ok(bytes, MediaType.APPLICATION_OCTET_STREAM_TYPE)
            .header("Content-Disposition", "attachment; filename=\"reply-${meta.position}.$extension\"")
    }

    @POST
    @Path("/{replyId}/approval")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.reply.approve", resource = "#replyId")
    fun approve(@PathParam("replyId") replyId: UUID, request: ApprovalRequest?): Response = http.handle {
        val actor = http.actor(REPLY_APPROVE, write = true)
        val version = request?.expectedVersion?.takeIf { it >= 0 } ?: throw BadRequestException()
        val digest = request.contentSha256?.takeIf { SHA256.matches(it) } ?: throw BadRequestException()
        Response.ok(store.approve(replyId, actor, version, digest))
    }

    @POST
    @Path("/{replyId}/withdrawal")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.reply.withdraw", resource = "#replyId")
    fun withdraw(@PathParam("replyId") replyId: UUID, request: WithdrawalRequest?): Response = http.handle {
        val version = request?.expectedVersion?.takeIf { it >= 0 } ?: throw BadRequestException()
        Response.ok(store.withdraw(replyId, http.actor(REPLY_DRAFT, write = true), version))
    }

    @POST
    @Path("/{replyId}/requeue")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.reply.requeue", resource = "#replyId")
    fun requeue(@PathParam("replyId") replyId: UUID, request: RequeueRequest?): Response = http.handle {
        val actor = http.actor(REPLY_REQUEUE, write = true)
        val version = request?.expectedVersion?.takeIf { it >= 0 } ?: throw BadRequestException()
        val reason = request.reason ?: throw BadRequestException()
        Response.ok(store.requeue(replyId, actor, version, reason))
    }

    private companion object {
        const val PAGE_SIZE = 50
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}
