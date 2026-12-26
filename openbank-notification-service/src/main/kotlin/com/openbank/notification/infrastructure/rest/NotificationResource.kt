// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.notification.domain.AccountRestrictionCopy
import com.openbank.notification.domain.ReleaseFailureCopy
import com.openbank.notification.domain.model.NotificationTemplate
import com.openbank.notification.domain.model.OperatorMessageTemplate
import com.openbank.notification.domain.model.OperatorMessageTemplateSensitivity
import com.openbank.notification.domain.model.TemplateSensitivity
import com.openbank.notification.infrastructure.persistence.entity.NotificationEntity
import com.openbank.notification.infrastructure.persistence.repository.NotificationRepository
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Instant
import java.util.UUID

// Customer-edge fetches one lookahead row for a 100-item global page.
private const val MAX_NOTIFICATION_PAGE_SIZE = 101
private const val KEYSET_PAGE_MODE = "KEYSET"

@Path("/api/v1/notifications")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Notifications")
class NotificationResource {

    @Inject lateinit var repo: NotificationRepository

    @Inject lateinit var customerContext: CustomerContextResolver

    @Inject lateinit var identity: SecurityIdentity

    /**
     * A caller that acts for a customer (#17843) lists that customer's records only: `partyId` must be
     * the party the header names. Without either one the answer is 404. Staff may omit both.
     */
    @GET
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "notification.list", resource = "")
    @Operation(summary = "List notifications (paginated)")
    suspend fun listNotifications(
        @QueryParam("page") @DefaultValue("0") page: Int,
        @QueryParam("size") @DefaultValue("20") size: Int,
        @QueryParam("partyId") partyId: UUID?,
        @QueryParam("beforeCreatedAt") beforeCreatedAt: String? = null,
        @QueryParam("beforeId") beforeId: UUID? = null,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID? = null,
    ): Response {
        customerContext.scope(customerPartyId).requireOwnership(partyId)
        if ((beforeCreatedAt == null) != (beforeId == null) || beforeCreatedAt != null && partyId == null) {
            return Response.status(Response.Status.BAD_REQUEST).build()
        }
        val beforeInstant = beforeCreatedAt?.let { raw ->
            val parsed = runCatching { Instant.parse(raw) }.getOrNull()
            parsed ?: return Response.status(Response.Status.BAD_REQUEST).build()
        }
        val boundedPage = page.coerceAtLeast(0)
        val boundedSize = size.coerceIn(1, MAX_NOTIFICATION_PAGE_SIZE)
        val (items, total, unreadCount) = if (partyId != null) {
            if (beforeInstant != null && beforeId != null) {
                repo.pageByPartyBefore(partyId, beforeInstant, beforeId, boundedSize)
            } else {
                repo.pageByParty(partyId, boundedPage, boundedSize)
            }
        } else {
            val (allItems, allTotal) = repo.pageAll(boundedPage, boundedSize)
            Triple(allItems, allTotal, null)
        }
        return Response.ok(
            mapOf(
                "items" to items.map { notificationSummary(it, includeProposalId = partyId != null) },
                "total" to total,
                "page" to boundedPage,
                "size" to boundedSize,
                "unreadCount" to unreadCount,
                "pageMode" to if (beforeInstant != null) KEYSET_PAGE_MODE else "OFFSET",
            ),
        ).build()
    }

    /**
     * The verified token decides the reach, never the header's absence (#17843). A caller that acts for
     * a customer reads that customer's own record only; without the header it reads nothing. The stored
     * text goes to a signed-in member of staff alone, so every machine reads the customer copy. Each
     * refusal is the same 404 as an unknown id.
     */
    @GET
    @Path("/{id}")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "notification.read", resource = "#id")
    @Operation(summary = "Get notification by ID")
    suspend fun getNotification(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID? = null,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        val n = repo.findById(id)?.takeIf { scope.permits(it.partyId) } ?: return notificationNotFound()
        val staff = scope == CustomerScope.Unscoped &&
            ServiceAccountIdentity.isInteractiveHumanToken(identity.principal)
        return Response.ok(notificationView(n, forCustomer = !staff)).build()
    }

    /**
     * Party-scoped single read for the customer app's fetch-on-tap (ADR-0135 §3, issue #1182).
     * The push payload now carries no amount/PII (see NotificationConsumer.sendPush); on tap the
     * app calls this to load the full detail. partyId is the edge-injected authoritative identity
     * (customer-edge translates the mobile JWT to ROLE_API and injects it) — the repository
     * SELECT is scoped by it, so a caller can never read another party's notification (IDOR guard,
     * same shape as [markRead]). A missing/other-party id is a 404 with no existence oracle.
     * The parameter is not trusted alone: the customer header must name the same party (#17843).
     */
    @GET
    @Path("/{id}/self")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_API", "ROLE_ADMIN")
    @Authorize(action = "notification.read.self", resource = "#id")
    @Operation(summary = "Get one of the caller's own notifications (party-scoped)")
    suspend fun getOwnNotification(
        @PathParam("id") id: UUID,
        @QueryParam("partyId") partyId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID? = null,
    ): Response {
        partyId ?: return Response.status(Response.Status.BAD_REQUEST)
            .entity(mapOf("code" to "BAD_REQUEST", "message" to "partyId query parameter is required")).build()
        val own = customerContext.scope(customerPartyId) == CustomerScope.Customer(partyId)
        val n = (if (own) repo.findByIdAndParty(id, partyId) else null)
            ?: return notificationNotFound()
        return Response.ok(notificationView(n, includeProposalId = true, forCustomer = true)).build()
    }

    /** One answer for an unknown id and for a record outside the caller's scope. */
    private fun notificationNotFound(): Response = Response.status(Response.Status.NOT_FOUND)
        .entity(mapOf("code" to "NOT_FOUND", "message" to "Notification not found")).build()

    private fun notificationView(
        n: NotificationEntity,
        includeProposalId: Boolean = false,
        forCustomer: Boolean,
    ): Map<String, Any?> {
        val body = bodyForRead(n.template, n.body)
        return notificationSummary(n, includeProposalId) +
            ("body" to if (forCustomer) bodyForCustomer(n.template, body) else body)
    }

    /** Copy that names no reason to the customer; staff read the stored text. */
    private fun bodyForCustomer(template: String, body: String): String = when (template) {
        NotificationTemplate.ACCOUNT_FROZEN.name -> AccountRestrictionCopy.forCustomer(body)
        NotificationTemplate.PAYMENT_RELEASE_FAILED.name -> ReleaseFailureCopy.forCustomer(body)
        else -> body
    }

    private fun notificationSummary(n: NotificationEntity, includeProposalId: Boolean): Map<String, Any?> = buildMap {
        put("id", n.notificationId)
        put("partyId", n.partyId)
        put("channel", n.channel)
        put("template", n.template)
        put("templateRevision", n.templateRevision)
        put("recipient", n.recipient)
        put("subject", n.subject)
        put("status", n.status)
        put("sentAt", n.sentAt)
        put("visibleAt", n.visibleAt)
        put("readAt", n.readAt)
        put("createdAt", n.createdAt)
        if (includeProposalId && n.template == NotificationTemplate.MCP_PAYMENT_DRAFT.name) {
            n.correlationId?.let { put("proposalId", it) }
        }
    }

    /**
     * Mark one notification read (customer notification center). partyId is the edge-injected
     * authoritative identity — the repository scopes the UPDATE by it, so a caller can never
     * mark another party's notification (IDOR guard, same pattern as DeviceResource.deactivate).
     * Idempotent: re-marking an already-read notification is a 204 no-op.
     * A customer-acting caller must send the header for the same party, or nothing changes (#17843).
     */
    @PATCH
    @Path("/{id}/read")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_API", "ROLE_ADMIN")
    @Authorize(action = "notification.mark-read", resource = "#id")
    @Operation(summary = "Mark a notification as read")
    suspend fun markRead(
        @PathParam("id") id: UUID,
        @QueryParam("partyId") partyId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID? = null,
    ): Response {
        partyId ?: return Response.status(Response.Status.BAD_REQUEST)
            .entity(mapOf("code" to "BAD_REQUEST", "message" to "partyId query parameter is required")).build()
        val permitted = customerContext.scope(customerPartyId).permits(partyId)
        return if (permitted && repo.markRead(id, partyId)) {
            Response.noContent().build()
        } else {
            notificationNotFound()
        }
    }

    /** Mark ALL of a party's notifications read, by the party rule of [markRead]. Returns the number flipped. */
    @PATCH
    @Path("/read-all")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_API", "ROLE_ADMIN")
    @Authorize(action = "notification.mark-read", resource = "")
    @Operation(summary = "Mark all of a party's notifications as read")
    suspend fun markAllRead(
        @QueryParam("partyId") partyId: UUID?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID? = null,
    ): Response {
        partyId ?: return Response.status(Response.Status.BAD_REQUEST)
            .entity(mapOf("code" to "BAD_REQUEST", "message" to "partyId query parameter is required")).build()
        customerContext.scope(customerPartyId).requireOwnership(partyId)
        val flipped = repo.markAllRead(partyId)
        return Response.ok(mapOf("marked" to flipped)).build()
    }

    /**
     * Second, independent control over the secret-template redaction (the first is
     * NotificationConsumer, which never persists a rendered secret). Rows written before
     * that fix — and any row whose write-path redaction failed — are redacted here on the
     * way out, so two controls must both fail to leak an OTP to an operator. Same
     * defense-in-depth shape as the ADR-0059 D3 scrubber.
     *
     * Checks BOTH template enums that can legitimately own this column (issue #1386): the
     * `template` string here is not exclusively [NotificationTemplate] — since ADR-0176,
     * [com.openbank.notification.application.OperatorMessageService] persists an
     * [OperatorMessageTemplate] name into the same column. The original single-enum lookup
     * failed open (returned [stored] unredacted with no check at all) for every
     * `OperatorMessageTemplate` row, silently reintroducing the exact secret-leak shape issue
     * #1325 closed for `NotificationTemplate`. Both current `OperatorMessageTemplate` constants
     * are non-secret, so this was latent, not exploitable — but a future one that embeds
     * something sensitive now has a real classifier to extend
     * ([OperatorMessageTemplateSensitivity]) instead of silently inheriting the fail-open path.
     *
     * A template string matching NEITHER enum returns [stored] verbatim rather than redacting.
     * That remains safe for the same reason as before: the write paths only ever persist a value
     * that parsed into one of these two enums (any other template is rejected as poison), so an
     * unmatched value here means an enum shrank after the row was written — and any such row was
     * already redacted by its write path or by V9. Fail-open keeps a legacy row readable instead
     * of 500-ing on it.
     */
    private fun bodyForRead(template: String, stored: String): String {
        val known = NotificationTemplate.entries.firstOrNull { it.name == template }
        if (known != null) {
            return if (TemplateSensitivity.isSecret(known)) TemplateSensitivity.REDACTED_BODY else stored
        }
        val operatorKnown = OperatorMessageTemplate.entries.firstOrNull { it.name == template }
        if (operatorKnown != null) {
            return if (OperatorMessageTemplateSensitivity.isSecret(operatorKnown)) {
                TemplateSensitivity.REDACTED_BODY
            } else {
                stored
            }
        }
        return stored
    }
}
