// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.port.out.ErasureReason
import com.openbank.account.application.usecase.ClientDocumentErasureService
import com.openbank.libs.audit.AuditChannel
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import java.util.UUID

/**
 * Lawful erasure of a client-supplied document (GDPR Art. 17 request, or a legal order): the
 * content is nulled and the row stays as a tombstone naming who erased it, when and why. Compliance
 * or legal counsel only, human staff only. Naturally idempotent — erasing an erased document
 * returns the existing tombstone — but the Idempotency-Key is still required, like every write here.
 */
@Path("/api/v1/protected-account-requests/{id}/client-documents/{documentId}/erasure")
@Produces(MediaType.APPLICATION_JSON)
class ClientDocumentErasureResource(
    private val service: ClientDocumentErasureService,
    private val identity: SecurityIdentity,
    private val audit: AuditEventPublisher,
) {
    @POST
    @RolesAllowed(Roles.COMPLIANCE, ProtectedAccountResource.LEGAL_COUNSEL)
    @Authorize(action = "account.protected.client-document-erase", resource = "#documentId")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Erase the content of a client-supplied document; the row stays as a tombstone")
    suspend fun erase(
        @PathParam("id") id: UUID?,
        @PathParam("documentId") documentId: UUID?,
        body: ErasureDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): ClientDocumentResponse {
        val actor = identity.requireHumanStaff()
        val requestId = requireNotNull(id) { "path parameter 'id' is required" }
        val docId = requireNotNull(documentId) { "path parameter 'documentId' is required" }
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val raw = requireNotNull(body?.reason) { "reason is required" }
        val reason = requireNotNull(PERSON_REASONS.firstOrNull { it.name == raw }) {
            "reason must be one of ${PERSON_REASONS.map { it.name }}"
        }
        val result = service.erase(requestId, docId, actor, reason)
        val tombstone = result.document
        if (result.erased) {
            // Audit the actor/reason that actually won the atomic erasure, not a replay's request.
            val stored = checkNotNull(tombstone.erasure)
            audit.publish(
                AuditEvent(
                    actorId = stored.by,
                    actorType = "HUMAN",
                    operation = "account.protected.client-document-erase",
                    resourceType = "protected-account-client-document",
                    resourceId = docId.toString(),
                    channel = AuditChannel.API,
                    payload = mapOf("requestId" to requestId.toString(), "reason" to stored.reason.name),
                ),
            )
        }
        return tombstone.toResponse()
    }

    private companion object {
        val PERSON_REASONS = listOf(ErasureReason.DATA_SUBJECT_REQUEST, ErasureReason.LEGAL_ORDER)
    }
}

data class ErasureDto(val reason: String? = null)
