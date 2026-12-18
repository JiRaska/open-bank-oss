// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.review

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.elevation.AdminElevation
import com.openbank.legalprocess.elevation.ELEVATION_RECORD_ATTRIBUTE
import com.openbank.legalprocess.elevation.elevationSubject
import com.openbank.legalprocess.isds.PostgresIsdsPoll
import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import com.openbank.libs.authz.ADMIN_ELEVATION_IDENTITY_ATTRIBUTE
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

// ADR-0397 D5 legal staff roles. No ADMIN/AUDITOR access here: D5 grants the legal inbox to legal
// roles only, and the auditor's read-only view is the separate Customer 360 panel (D6).
internal const val LEGAL_INTAKE = "ROLE_LEGAL_INTAKE"
internal const val LEGAL_OFFICER = "ROLE_LEGAL_OFFICER"
internal const val LEGAL_APPROVER = "ROLE_LEGAL_APPROVER"
internal const val LEGAL_COUNSEL = "ROLE_LEGAL_COUNSEL"
internal const val LEGAL_SUPERVISOR = "ROLE_LEGAL_SUPERVISOR"

internal val INBOX_READ = setOf(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal val INBOX_EVIDENCE = setOf(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal val INBOX_ASSIGN = setOf(LEGAL_INTAKE, LEGAL_SUPERVISOR)

internal data class AssignmentRequest
@JsonCreator
constructor(
    @JsonProperty("team") val team: ReviewTeam?,
    @JsonProperty("expectedRevision") val expectedRevision: Int?,
)

internal data class CourtNoticeAttestationRequest
@JsonCreator
constructor(
    @JsonProperty("debtorPartyId") val debtorPartyId: UUID?,
    @JsonProperty("expectedRevision") val expectedRevision: Int?,
)

internal data class InboxPage(val items: List<InboxReceipt>, val hasMore: Boolean)

@Path("/api/v1/legal-inbox")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)
internal class LegalInboxResource(
    private val review: PostgresInboxReview,
    private val poll: PostgresIsdsPoll,
    private val identity: SecurityIdentity,
    /**
     * Mailbox scoping. ADR-0397 has no per-mailbox role, so the ISDS mailboxes the legal team may
     * see are a deployment setting (comma-separated keys). Empty ⇒ every request is 403.
     */
    @ConfigProperty(name = "legal.inbox.mailboxes") private val mailboxKeys: Optional<List<String>>,
) {
    @GET
    @Path("/isds-runs")
    @Authorize(action = "legal.inbox.runs.inspect")
    fun isdsRuns(): Response {
        val operator = operator()
        val mailboxes = operator.mailboxes.map { it.removePrefix("isds:") }
        val runs = review.auditedRead(operator, "ISDS_RUNS") { db -> poll.recent(db, mailboxes) }
        return privateResponse(Response.ok(runs))
    }

    @GET
    @Authorize(action = "legal.inbox.browse")
    fun list(@QueryParam("offset") @DefaultValue("0") offset: Int): Response {
        if (offset < 0) throw BadRequestException()
        val rows = review.list(operator(), offset)
        return privateResponse(Response.ok(InboxPage(rows.take(PAGE_SIZE), rows.size > PAGE_SIZE)))
    }

    @GET
    @Path("/{id}")
    @Authorize(action = "legal.inbox.receipt.inspect", resource = "#id")
    fun detail(@PathParam("id") id: UUID): Response = handle {
        val detail = review.detail(
            id,
            operator(),
            INBOX_EVIDENCE.any(identity::hasRole),
            INBOX_ASSIGN.any(identity::hasRole),
        )
        Response.ok(detail)
    }

    @GET
    @Path("/{id}/originals/{file}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    @Authorize(action = "legal.inbox.evidence.download", resource = "#id")
    fun download(@PathParam("id") id: UUID, @PathParam("file") file: String?): Response = handle {
        val operator = operator(INBOX_EVIDENCE)
        val original = when (file) {
            "message" -> EvidenceFile.MESSAGE
            "delivery" -> EvidenceFile.DELIVERY
            else -> throw NotFoundException()
        }
        Response.ok(review.original(id, operator, original), MediaType.APPLICATION_OCTET_STREAM_TYPE)
            .header("Content-Disposition", "attachment; filename=\"isds-${original.name.lowercase()}.zfo\"")
    }

    @POST
    @Path("/{id}/extract")
    @Authorize(action = "legal.inbox.extract", resource = "#id")
    fun extract(@PathParam("id") id: UUID): Response = handle {
        review.extract(id, operator(INBOX_EVIDENCE))
        Response.ok(mapOf("status" to "ok"))
    }

    @POST
    @Path("/{id}/assignment")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.inbox.assign", resource = "#id")
    fun assign(@PathParam("id") id: UUID, request: AssignmentRequest?): Response = handle {
        val operator = operator(INBOX_ASSIGN)
        val team = request?.team ?: throw BadRequestException()
        val revision = request.expectedRevision?.takeIf { it >= 0 } ?: throw BadRequestException()
        review.assign(id, operator, team, revision)
        Response.ok(mapOf("status" to "ok"))
    }

    @POST
    @Path("/{id}/court-notice-attestation")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "legal.inbox.court-notice.attest", resource = "#id")
    fun attestCourtNotice(@PathParam("id") id: UUID, request: CourtNoticeAttestationRequest?): Response = handle {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) throw ForbiddenException()
        val debtor = request?.debtorPartyId ?: throw BadRequestException()
        val revision = request.expectedRevision?.takeIf { it >= 0 } ?: throw BadRequestException()
        review.attestCourtNotice(id, operator(setOf(LEGAL_INTAKE)), debtor, revision)
        Response.ok(mapOf("status" to "ok"))
    }

    private fun operator(required: Set<String> = INBOX_READ): InboxOperator {
        if (required.none(identity::hasRole)) throw ForbiddenException()
        val mailboxes = inboxMailboxNamespaces(mailboxKeys.orElse(emptyList()))
        val subject = identity.principal.name
        if (mailboxes.isEmpty() || subject.isBlank() || subject.length > MAX_SUBJECT_LENGTH) throw ForbiddenException()
        return InboxOperator(subject, mailboxes, restrictedAccess(identity))
    }

    private fun handle(block: () -> Response.ResponseBuilder): Response {
        val response = try {
            block()
        } catch (_: ReceiptMissing) {
            Response.status(Response.Status.NOT_FOUND)
        } catch (_: RevisionConflict) {
            Response.status(Response.Status.CONFLICT)
        } catch (_: CourtNoticeNotVerifiable) {
            Response.status(Response.Status.CONFLICT)
        }
        return privateResponse(response)
    }

    private fun privateResponse(builder: Response.ResponseBuilder): Response = builder
        .header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .build()

    private companion object {
        const val PAGE_SIZE = 50
        const val MAX_SUBJECT_LENGTH = 255
    }
}

/**
 * THE rule for who sees a restricted receipt in the inbox (ADR-0406 D7, a working default the owner
 * may change; change it here and there). An elevation only ever adds role names to an ADMIN, so under
 * one no role is read at all. The one exception is a stored record marked restricted and approved by
 * a second person (owner decision 2026-12-18). The triager exception needs the same token `sub` and
 * an intake role held directly now.
 */
internal fun restrictedAccess(identity: SecurityIdentity): RestrictedAccess {
    if (identity.getAttribute<Any>(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE) != null) {
        val record = identity.getAttribute<AdminElevation>(ELEVATION_RECORD_ATTRIBUTE)
        return if (record?.restrictedGranted() == true) RestrictedAccess.ALL else RestrictedAccess.NONE
    }
    if (CLEARED.any(identity::hasRole)) return RestrictedAccess.ALL
    return RestrictedAccess(all = false, triagerSub = triagerSub(identity))
}

/** ADR-0406 D7 rules 1 and 2: roles that see every restricted receipt when held directly. */
private val CLEARED = setOf(LEGAL_RESTRICTED, LEGAL_COUNSEL, LEGAL_SUPERVISOR)

/** The verified `sub` of a person holding intake directly; null under an elevation or without one. */
internal fun triagerSub(identity: SecurityIdentity): String? = elevationSubject(identity)?.takeIf {
    identity.hasRole(LEGAL_INTAKE) &&
        identity.getAttribute<Any>(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE) == null &&
        ServiceAccountIdentity.isHumanStaff(identity)
}

private val MAILBOX = Regex("[a-z0-9][a-z0-9._:-]{0,122}")

internal fun inboxMailboxNamespaces(keys: List<String>): List<String> = keys.asSequence()
    .map(String::trim)
    .filter(MAILBOX::matches)
    .map { "isds:$it" }
    .toList()
