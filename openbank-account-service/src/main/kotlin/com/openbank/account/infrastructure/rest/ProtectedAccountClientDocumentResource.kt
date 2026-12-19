// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.ClientDocumentKind
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.usecase.ClientDocumentInput
import com.openbank.account.application.usecase.ProtectedAccountStatusService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
import com.openbank.libs.security.Roles
import io.quarkus.logging.Log
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.openapi.annotations.Operation
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Front-line hand-over of a document the client brought in for a protected-account request
 * (e.g. a copy of the court's letter). Stored append-only and always UNVERIFIED. It changes
 * nothing on the request: not its status, escalation or operationalDueBy, and it never binds a
 * court `sourceMessageId` — recording and verifying the real notice stays with legal
 * (`account.protected.notice`, intake/counsel only).
 */
@Path("/api/v1/protected-account-requests/{id}/client-documents")
@Produces(MediaType.APPLICATION_JSON)
class ProtectedAccountClientDocumentResource(
    private val service: ProtectedAccountStatusService,
    private val identity: SecurityIdentity,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {
    /** Ids and times only, for the roles that may erase: it exists so they can find what to erase. */
    @GET
    @RolesAllowed(Roles.COMPLIANCE, ProtectedAccountResource.LEGAL_COUNSEL)
    @Authorize(action = "account.protected.client-document-inventory", resource = "#id")
    @Operation(summary = "List the client-supplied documents of a protected-account request (metadata only)")
    suspend fun inventory(@PathParam("id") id: UUID?): Response {
        identity.requireHumanStaff()
        val requestId = requireNotNull(id) { "path parameter 'id' is required" }
        val items = service.clientDocuments(requestId).map {
            ClientDocumentInventoryEntry(it.id, it.kind.name, it.suppliedAt, it.erasedAt)
        }
        return Response.ok(items).header("Cache-Control", "no-store").build()
    }

    @POST
    @RolesAllowed(
        Roles.OPERATOR,
        Roles.SUPERVISOR,
        ProtectedAccountResource.LEGAL_INTAKE,
        ProtectedAccountResource.LEGAL_OFFICER,
    )
    @Authorize(action = "account.protected.client-document", resource = "#id")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Hand over a client-supplied (unverified) document for a protected-account request")
    suspend fun attach(
        @PathParam("id") id: UUID?,
        body: ClientDocumentDto?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val actor = identity.requireHumanStaff()
        val requestId = requireNotNull(id) { "path parameter 'id' is required" }
        val input = requireNotNull(body) { "request body is required" }.toInput()
        val key = requireNotNull(idempotencyKey) { "Idempotency-Key header is required" }
        require(key.isNotBlank()) { "Idempotency-Key header is required" }
        val scope = IdempotencyScope("account-protected-client-document", actor)
        val hash = RequestFingerprints.of(objectMapper, "POST", "$ROOT/$requestId/client-documents", body)
        when (
            val reserved = idempotencyStore.reserve(
                scope,
                key,
                hash,
                IdempotencyStore.DEFAULT_IN_FLIGHT_TTL_SECONDS,
            )
        ) {
            is ReserveResult.Replay -> return Response.status(reserved.record.statusCode)
                .entity(reserved.record.responseBody)
                .type(MediaType.APPLICATION_JSON)
                .header("X-Idempotency-Replayed", "true")
                .build()
            ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()
            ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()
            ReserveResult.Reserved -> Unit
        }
        var stored: ClientSuppliedDocument? = null
        val documentId = UUID.nameUUIDFromBytes(
            "${scope.storeKey(key)}:$hash".toByteArray(StandardCharsets.UTF_8),
        )
        try {
            stored = service.attachClientDocument(requestId, documentId, input, actor)
        } finally {
            if (stored == null) {
                withContext(NonCancellable) {
                    runCatching { idempotencyStore.release(scope, key, hash) }
                        .onFailure { Log.warn("Failed to release client-document reservation", it) }
                }
            }
        }
        val document = checkNotNull(stored)
        // Ids only: no file name, reference or content in logs.
        Log.infof("client document %s handed over for protected-account request %s", document.id, requestId)
        val payload = objectMapper.writeValueAsString(document.toResponse())
        val status = Response.Status.CREATED.statusCode
        idempotencyStore.save(scope, key, hash, status, payload, IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS)
        return Response.status(status).entity(payload).type(MediaType.APPLICATION_JSON).build()
    }

    private companion object {
        const val ROOT = "/api/v1/protected-account-requests"
    }
}

data class ClientDocumentDto(
    val kind: String? = null,
    val reference: String? = null,
    val fileName: String? = null,
    val contentType: String? = null,
    val contentBase64: String? = null,
) {
    fun toInput(): ClientDocumentInput {
        val k = requireNotNull(kind) { "kind is required" }
        val parsedKind = requireNotNull(ClientDocumentKind.entries.firstOrNull { it.name == k }) {
            "kind must be one of ${ClientDocumentKind.entries.map { it.name }}"
        }
        // Reject before decoding anything implausibly large (base64 is 4/3 of the payload).
        require(contentBase64 == null || contentBase64.length <= MAX_BASE64) { "content exceeds the size limit" }
        val bytes = contentBase64?.let {
            requireNotNull(
                runCatching {
                    Base64.getDecoder().decode(it)
                }.getOrNull(),
            ) { "contentBase64 is not valid base64" }
        }
        return ClientDocumentInput(
            kind = parsedKind,
            reference = requireNotNull(reference) { "reference is required" },
            fileName = fileName,
            contentType = contentType,
            content = bytes,
        )
    }

    private companion object {
        const val MAX_BASE64 = (ProtectedAccountStatusService.MAX_CONTENT_BYTES / 3 + 1) * 4
    }
}

/** Deliberately without `reference` and `fileName`: both are free text that can name a person. */
data class ClientDocumentInventoryEntry(val id: UUID, val kind: String, val suppliedAt: Instant, val erasedAt: Instant?)

/**
 * Deliberately without `reference` and `fileName`: both are free text that can name a person, the
 * caller just sent them, and this body is kept in the idempotency store for replay, where a later
 * erasure could not reach them.
 */
data class ClientDocumentResponse(
    val id: UUID,
    val requestId: UUID,
    val kind: String,
    val contentType: String?,
    val sizeBytes: Int?,
    val verification: String,
    val suppliedBy: String,
    val suppliedAt: Instant,
    val retainUntil: Instant,
    val erasedAt: Instant?,
    val erasedBy: String?,
    val erasureReason: String?,
)

internal fun ClientSuppliedDocument.toResponse() = ClientDocumentResponse(
    id = id,
    requestId = requestId,
    kind = kind.name,
    contentType = contentType,
    sizeBytes = sizeBytes,
    verification = verification,
    suppliedBy = suppliedBy,
    suppliedAt = suppliedAt,
    retainUntil = retainUntil,
    erasedAt = erasure?.at,
    erasedBy = erasure?.by,
    erasureReason = erasure?.reason?.name,
)
