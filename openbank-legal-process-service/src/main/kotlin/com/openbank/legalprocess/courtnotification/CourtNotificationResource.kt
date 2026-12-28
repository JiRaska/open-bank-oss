// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.openbank.legalprocess.reply.CreateReplyRequest
import com.openbank.legalprocess.reply.REPLY_DRAFT
import com.openbank.legalprocess.reply.REPLY_READ
import com.openbank.legalprocess.reply.ReplyHttp
import com.openbank.legalprocess.reply.toInput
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

internal val UNMATCHED_READ = setOf(LEGAL_SUPERVISOR, LEGAL_COUNSEL)

internal data class CourtNotificationPage(val items: List<CourtNotificationView>, val hasMore: Boolean)

/**
 * Open §304c(1) court-notification obligations and the drafting of their notices. Approval,
 * withdrawal and sending are the ordinary reply endpoints (`/api/v1/legal-replies/{replyId}/...`):
 * a court notice is a reply with a statutory deadline, under the same four-eyes and evidence rules.
 */
@Path("/api/v1/legal-court-notifications")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal class CourtNotificationResource(private val store: PostgresCourtNotifications, private val http: ReplyHttp) {
    @GET
    @Authorize(action = "legal.court-notification.browse")
    fun open(@QueryParam("offset") @DefaultValue("0") offset: Int): Response = http.handle {
        if (offset < 0) throw BadRequestException()
        val rows = store.open(http.actor(REPLY_READ), offset)
        Response.ok(
            CourtNotificationPage(
                rows.take(PostgresCourtNotifications.PAGE_SIZE),
                rows.size > PostgresCourtNotifications.PAGE_SIZE,
            ),
        )
    }

    /** Duties with no known court: supervisor or counsel, and `legal:restricted`, only. */
    @GET
    @Path("/unmatched")
    @RolesAllowed(LEGAL_SUPERVISOR, LEGAL_COUNSEL)
    @Authorize(action = "legal.court-notification.unmatched.read")
    fun unmatched(@QueryParam("offset") @DefaultValue("0") offset: Int): Response = http.handle {
        if (offset < 0) throw BadRequestException()
        val rows = store.unmatched(http.actor(UNMATCHED_READ), offset)
        Response.ok(
            CourtNotificationPage(
                rows.take(PostgresCourtNotifications.PAGE_SIZE),
                rows.size > PostgresCourtNotifications.PAGE_SIZE,
            ),
        )
    }

    @GET
    @Path("/{notificationId}")
    @Authorize(action = "legal.court-notification.inspect", resource = "#notificationId")
    fun detail(@PathParam("notificationId") notificationId: UUID): Response = http.handle {
        Response.ok(store.detail(notificationId, http.actor(REPLY_READ)))
    }

    /** The recipient and the deadline come from the obligation; a body naming either is a 400. */
    @POST
    @Path("/{notificationId}/notice")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.court-notification.draft", resource = "#notificationId")
    fun draft(@PathParam("notificationId") notificationId: UUID, request: CreateReplyRequest?): Response = http.handle {
        val actor = http.actor(REPLY_DRAFT, write = true)
        val body = request ?: throw BadRequestException()
        if (body.recipientOverride != null || body.dueDate != null) throw BadRequestException()
        Response.status(Response.Status.CREATED).entity(store.draft(notificationId, actor, body.toInput()))
    }
}
