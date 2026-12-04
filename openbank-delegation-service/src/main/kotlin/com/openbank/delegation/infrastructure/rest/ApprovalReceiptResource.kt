// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.delegation.application.usecase.PaymentProposalService
import com.openbank.delegation.domain.model.PaymentProposalNotFoundException
import com.openbank.delegation.infrastructure.receipt.ReceiptKeySet
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import java.util.UUID

/**
 * ADR-0401 receipt reads, for the customer edge only (the same caller and `delegation.proposal.read`
 * action as the proposal reads).
 *
 * - `GET /{proposalId}`: the customer's own receipt. `PENDING` until the signer has signed it, then
 *   `SIGNED` with the published receipt (signed body + `signature`). Another party's proposal, or a
 *   proposal with no receipt, is a 404 — never a 403 that would confirm the id exists. No PII: the
 *   receipt binds the instruction by hash only.
 * - `GET /keys`: the published key set (current + retired keys with their validity windows), read
 *   only. It is public material; it sits behind the edge only because the edge is this service's
 *   sole customer-facing caller.
 */
@Path("/api/v1/payment-proposal-receipts")
@Produces(MediaType.APPLICATION_JSON)
class ApprovalReceiptResource(
    private val proposals: PaymentProposalService,
    private val keySet: ReceiptKeySet,
    private val mapper: ObjectMapper,
) {
    @Inject
    lateinit var identity: SecurityIdentity

    @GET
    @Path("/keys")
    @RolesAllowed("ROLE_OPERATOR")
    @Authorize(action = "delegation.proposal.read")
    fun keys(): Map<String, List<Map<String, Any>>> {
        requireEdge()
        return keySet.keys()
    }

    @GET
    @Path("/{proposalId}")
    @RolesAllowed("ROLE_OPERATOR")
    @Authorize(action = "delegation.proposal.read", resource = "#proposalId")
    suspend fun receipt(
        @PathParam("proposalId") proposalId: UUID,
        @QueryParam("partyId") partyId: UUID?,
        @HeaderParam(PaymentProposalResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): ReceiptView {
        requireEdge()
        if (partyId == null || customerPartyId == null || partyId != customerPartyId) {
            throw ForbiddenException("receipts are visible only to their own customer")
        }
        // Ownership first, through the same lookup as the proposal read: a stranger gets 404.
        proposals.get(proposalId, partyId)
        val row = Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Array<Any?>>(RECEIPT_SQL).setParameter("proposal", proposalId).resultList
            }
        }.awaitSuspending().singleOrNull() ?: throw PaymentProposalNotFoundException()
        val status = row[COL_STATUS] as String
        val receipt = if (status == SIGNED) published(row[COL_BODY] as String, row[COL_SIGNATURE] as String) else null
        return ReceiptView(
            proposalId = proposalId,
            receiptId = row[COL_RECEIPT] as UUID,
            status = status,
            receipt = receipt,
        )
    }

    private fun published(signedBody: String, signature: String): JsonNode =
        (mapper.readTree(signedBody) as ObjectNode).put("signature", signature)

    private fun requireEdge() {
        if (!ServiceAccountIdentity.isPrincipal(identity, PaymentProposalResource.EDGE_PRINCIPAL)) {
            throw ForbiddenException("approval receipts are available to the customer edge only")
        }
    }

    /** `receipt` is null while PENDING; when SIGNED it is the exact object a verifier checks. */
    data class ReceiptView(val proposalId: UUID, val receiptId: UUID, val status: String, val receipt: JsonNode?)

    private companion object {
        const val SIGNED = "SIGNED"
        const val COL_STATUS = 0
        const val COL_RECEIPT = 1
        const val COL_BODY = 2
        const val COL_SIGNATURE = 3
        const val RECEIPT_SQL = """
            SELECT status, receipt_id, signed_body, signature
            FROM delegation_approval_receipts WHERE proposal_id = :proposal
        """
    }
}
