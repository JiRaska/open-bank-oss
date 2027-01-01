// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.elevation.elevationSubject
import com.openbank.legalprocess.elevation.restrictedCaseId
import com.openbank.legalprocess.elevation.restrictedClearance
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.legalprocess.review.triagerSub
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.LocalDate
import java.util.Base64
import java.util.Optional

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

@JsonIgnoreProperties(ignoreUnknown = false)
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
) {
    /** additionalProperties: false — an unknown field is a 400, never silently ignored. */
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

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

internal data class RequeueRequest
@JsonCreator
constructor(
    @JsonProperty("expectedVersion") val expectedVersion: Int?,
    @JsonProperty("reason") val reason: String?,
)

internal data class ReplyPage(val items: List<ReplyView>, val hasMore: Boolean)

internal data class RefusalBody(val refusal: ReplyRefusal)

/** Who may do what with replies (legal-orders operating model (PR #17943) D5): officers draft, approvers approve, never the same person. */
internal val REPLY_READ = setOf(LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal val REPLY_DRAFT = setOf(LEGAL_OFFICER, LEGAL_SUPERVISOR)
internal val REPLY_APPROVE = setOf(LEGAL_APPROVER)

/** Re-releasing a SEND_FAILED reply (#18747) is a supervisor decision. */
internal val REPLY_REQUEUE = setOf(LEGAL_SUPERVISOR)

/** Identity, mailbox scope and error mapping shared by the two reply resources. */
@ApplicationScoped
internal class ReplyHttp(
    private val identity: SecurityIdentity,
    @ConfigProperty(name = "legal.inbox.mailboxes") private val mailboxKeys: Optional<List<String>>,
) {
    fun actor(required: Set<String>, write: Boolean = false): ReplyActor {
        val scope = restrictedCaseId(identity)
        if (required.none(identity::hasRole) || (write && scope != null)) throw ForbiddenException()
        val mailboxes = mailboxKeys.orElse(emptyList()).asSequence()
            .map { it.trim() }
            .filter { MAILBOX.matches(it) }
            .map { "isds:$it" }
            .toList()
        val subject = identity.principal.name
        if (mailboxes.isEmpty() || subject.isBlank() || subject.length > MAX_SUBJECT_LENGTH) throw ForbiddenException()
        return ReplyActor(
            InboxOperator(subject, mailboxes, restrictedCaseId = scope),
            supervisor = identity.hasRole(LEGAL_SUPERVISOR),
            restrictedClearance = restrictedClearance(identity),
            triagerSub = triagerSub(identity),
            personSub = elevationSubject(identity),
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
        ReplyRefusal.UNCLASSIFIED,
        ReplyRefusal.CLASSIFIER_IS_MAKER,
        ReplyRefusal.CLASSIFIER_IS_CHECKER,
        -> Response.Status.FORBIDDEN
        ReplyRefusal.NOT_A_DRAFT,
        ReplyRefusal.NOT_SEND_FAILED,
        ReplyRefusal.VERSION_CONFLICT,
        ReplyRefusal.CONTENT_CHANGED,
        ReplyRefusal.OBLIGATION_ALREADY_DRAFTED,
        -> Response.Status.CONFLICT
        else -> Response.Status.BAD_REQUEST
    }

    private companion object {
        const val MAX_SUBJECT_LENGTH = 255
        val MAILBOX = Regex("[a-z0-9][a-z0-9._:-]{0,122}")
    }
}

internal fun CreateReplyRequest.toInput(): ReplyDraftInput = ReplyDraftInput(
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

internal data class ClassificationRequest
@JsonCreator
constructor(
    @JsonProperty("restricted") val restricted: Boolean?,
    @JsonProperty("allowedBases") val allowedBases: List<LegalBasis>?,
    @JsonProperty("reason") val reason: String?,
) {
    @Suppress("UnusedParameter", "UNUSED_PARAMETER")
    @JsonAnySetter
    fun unknown(name: String, value: Any?): Unit = throw BadRequestException("Unknown property")
}

/** Who triages an inbound request: intake or counsel, never the officer who drafts the reply. */
internal val RECEIPT_CLASSIFY = setOf(LEGAL_INTAKE, LEGAL_COUNSEL)
