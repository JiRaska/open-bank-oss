// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.LocalDate
import java.util.Base64
import java.util.Optional
import java.util.UUID

internal data class AttachmentRequest
@JsonCreator
constructor(
    @JsonProperty("fileName") val fileName: String?,
    @JsonProperty("mimeType") val mimeType: String?,
    @JsonProperty("contentBase64") val contentBase64: String?,
)

internal data class RecipientOverrideRequest
@JsonCreator
constructor(
    @JsonProperty("databoxId") val databoxId: String?,
    @JsonProperty("reason") val reason: String?,
)

internal data class CreateReplyRequest
@JsonCreator
constructor(
    @JsonProperty("legalBasis") val legalBasis: LegalBasis?,
    @JsonProperty("disclosedFields") val disclosedFields: List<DisclosureField>?,
    @JsonProperty("restricted") val restricted: Boolean?,
    @JsonProperty("annotation") val annotation: String?,
    @JsonProperty("toHands") val toHands: String?,
    @JsonProperty("recipientRefNumber") val recipientRefNumber: String?,
    @JsonProperty("senderRefNumber") val senderRefNumber: String?,
    @JsonProperty("dueDate") val dueDate: LocalDate?,
    @JsonProperty("recipientOverride") val recipientOverride: RecipientOverrideRequest?,
    @JsonProperty("attachments") val attachments: List<AttachmentRequest>?,
)

internal data class ApprovalRequest
@JsonCreator
constructor(
    @JsonProperty("expectedVersion") val expectedVersion: Int?,
    @JsonProperty("contentSha256") val contentSha256: String?,
)

internal data class WithdrawalRequest
@JsonCreator
constructor(
    @JsonProperty("expectedVersion") val expectedVersion: Int?,
)

internal data class ReplyPage(val items: List<ReplyView>, val hasMore: Boolean)

internal data class RefusalBody(val refusal: ReplyRefusal)

/** Who may do what with replies (ADR-0397 D5): officers draft, approvers approve, never the same person. */
internal val REPLY_READ = setOf(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal val REPLY_DRAFT = setOf(LEGAL_OFFICER, LEGAL_SUPERVISOR)
internal val REPLY_APPROVE = setOf(LEGAL_APPROVER)

/** Identity, mailbox scope and error mapping shared by the two reply resources. */
@ApplicationScoped
internal class ReplyHttp(
    private val identity: SecurityIdentity,
    @ConfigProperty(name = "legal.inbox.mailboxes") private val mailboxKeys: Optional<List<String>>,
) {
    fun actor(required: Set<String>): ReplyActor {
        if (required.none(identity::hasRole)) throw ForbiddenException()
        val mailboxes = mailboxKeys.orElse(emptyList()).asSequence()
            .map { it.trim() }
            .filter { MAILBOX.matches(it) }
            .map { "isds:$it" }
            .toList()
        val subject = identity.principal.name
        if (mailboxes.isEmpty() || subject.isBlank() || subject.length > MAX_SUBJECT_LENGTH) throw ForbiddenException()
        return ReplyActor(
            InboxOperator(subject, mailboxes),
            supervisor = identity.hasRole(LEGAL_SUPERVISOR),
            restrictedClearance = identity.hasRole(LEGAL_RESTRICTED),
        )
    }

    fun handle(block: () -> Response.ResponseBuilder): Response {
        val response = try {
            block()
        } catch (_: ReplyMissing) {
            Response.status(Response.Status.NOT_FOUND)
        } catch (refused: ReplyRefused) {
            Response.status(status(refused.refusal)).entity(RefusalBody(refused.refusal))
        }
        return response.header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff").build()
    }

    private fun status(refusal: ReplyRefusal): Response.Status = when (refusal) {
        ReplyRefusal.MAKER_IS_CHECKER,
        ReplyRefusal.MACHINE_PRINCIPAL,
        ReplyRefusal.RESTRICTED_CLEARANCE,
        ReplyRefusal.NOT_MAKER,
        -> Response.Status.FORBIDDEN
        ReplyRefusal.NOT_A_DRAFT,
        ReplyRefusal.VERSION_CONFLICT,
        ReplyRefusal.CONTENT_CHANGED,
        -> Response.Status.CONFLICT
        else -> Response.Status.BAD_REQUEST
    }

    private companion object {
        const val MAX_SUBJECT_LENGTH = 255
        val MAILBOX = Regex("[a-z0-9][a-z0-9._:-]{0,122}")
    }
}

private fun CreateReplyRequest.toInput(): ReplyDraftInput = ReplyDraftInput(
    legalBasis = legalBasis ?: throw BadRequestException(),
    disclosedFields = disclosedFields?.toSet() ?: throw BadRequestException(),
    restricted = restricted ?: throw BadRequestException(),
    annotation = annotation ?: throw BadRequestException(),
    toHands = toHands,
    recipientRefNumber = recipientRefNumber,
    senderRefNumber = senderRefNumber,
    attachments = attachments.orEmpty().map { it.toAttachment() },
    dueDate = dueDate,
)

private fun AttachmentRequest.toAttachment(): ReplyAttachment {
    val decoded = contentBase64?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
    if (decoded == null || fileName == null || mimeType == null) throw BadRequestException()
    return ReplyAttachment(fileName, mimeType, decoded)
}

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
        val actor = http.actor(REPLY_DRAFT)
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
        val actor = http.actor(REPLY_APPROVE)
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
        Response.ok(store.withdraw(replyId, http.actor(REPLY_DRAFT), version))
    }

    private companion object {
        const val PAGE_SIZE = 50
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}
