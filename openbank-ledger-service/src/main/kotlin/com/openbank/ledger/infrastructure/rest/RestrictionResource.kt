// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.openbank.ledger.application.port.`in`.RestrictionProjectionUseCase
import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.util.UUID

/** Wire form of one restriction snapshot, schema version 1. Every field nullable: absence is a 400. */
data class RestrictionSnapshotRequest(
    val schemaVersion: Int? = null,
    val revision: Long? = null,
    val source: String? = null,
    val scope: RestrictionScopeDto? = null,
    val legalKind: String? = null,
    val representationRef: UUID? = null,
    val disposition: String? = null,
    val amount: RestrictionAmountDto? = null,
    val protectedAmount: RestrictionAmountDto? = null,
    val tippingOff: String? = null,
    val contentSha256: String? = null,
) {
    /**
     * Every property the schema does not declare, `reasonCode` included. The reason stays with the
     * owner's audited lookup (need-to-know, ADR-0397), so the ledger refuses it instead of dropping it.
     */
    @get:JsonIgnore
    val undeclared: MutableSet<String> = sortedSetOf()

    @JsonAnySetter
    fun undeclared(name: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
        undeclared += name
    }
}

data class RestrictionScopeDto(val type: String? = null, val id: UUID? = null, val currency: String? = null)

data class RestrictionAmountDto(val type: String? = null, val value: BigDecimal? = null, val currency: String? = null)

data class RestrictionProjectionResponse(val restrictionId: UUID, val outcome: String, val accountRevision: Long)

/**
 * The production enrolment path of the restriction fence: a restriction owner (legal-process today)
 * PUTs complete, revisioned snapshots. Idempotent; a STALE or DUPLICATE delivery answers 200 with
 * that outcome and changes nothing; a same-revision CONFLICT answers 409.
 */
@Path("/api/v1/ledger/restrictions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Restriction", description = "Projection of shared account restrictions into the posting fence")
class RestrictionResource(private val useCase: RestrictionProjectionUseCase) {

    @PUT
    @Path("/{restrictionId}")
    @RolesAllowed(Roles.API)
    // Its own action, never ledger.create: only the restriction owner's machine identity is
    // admitted (ledger_rest_ext.rego), no staff role, no shared client.
    @Authorize(action = "ledger.restriction.apply", resource = "#restrictionId")
    @Operation(summary = "Apply one revisioned restriction snapshot to the posting fence")
    suspend fun apply(
        @PathParam("restrictionId") restrictionId: String,
        body: RestrictionSnapshotRequest?,
    ): Response {
        val id = parseUuid(restrictionId, "restrictionId")
        val restriction = toDomain(id, requireNotNull(body) { "request body is required" })
        val projection = useCase.project(restriction)
        return Response.ok(
            RestrictionProjectionResponse(id, projection.outcome.name, projection.accountRevision),
        ).build()
    }

    private fun toDomain(id: UUID, b: RestrictionSnapshotRequest): Restriction {
        require(b.schemaVersion == SCHEMA_VERSION) { "schemaVersion must be $SCHEMA_VERSION" }
        require(b.undeclared.isEmpty()) {
            "unknown field(s) ${b.undeclared}; a reason code stays with the restriction owner"
        }
        val scope = requireNotNull(b.scope) { "scope is required" }
        val scopeId = requireNotNull(scope.id) { "scope.id is required" }
        return Restriction(
            identity = RestrictionIdentity(
                restrictionId = id,
                source = enumOf<RestrictionSource>(b.source, "source"),
                scope = when (scope.type) {
                    "PARTY" -> RestrictionScope.Party(scopeId)
                    "ACCOUNT" -> RestrictionScope.Account(scopeId)
                    "POCKET" -> RestrictionScope.Pocket(scopeId, currency(scope.currency, "scope.currency"))
                    else -> throw IllegalArgumentException("scope.type must be PARTY, ACCOUNT or POCKET")
                },
                legalKind = b.legalKind?.let { enumOf<LegalKind>(it, "legalKind") },
            ),
            revision = requireNotNull(b.revision) { "revision is required" },
            disposition = enumOf<RestrictionDisposition>(b.disposition, "disposition"),
            amount = b.amount?.let(::amount),
            protectedAmount = b.protectedAmount?.let {
                amount(it) as? RestrictionAmount.Limited
                    ?: throw IllegalArgumentException("protectedAmount must be LIMITED")
            },
            tippingOff = enumOf<TippingOffClass>(b.tippingOff, "tippingOff"),
            contentSha256 = requireNotNull(b.contentSha256) { "contentSha256 is required" },
            representationRef = b.representationRef,
        )
    }

    private fun amount(dto: RestrictionAmountDto): RestrictionAmount = when (dto.type) {
        "FULL" -> RestrictionAmount.Full
        "LIMITED" -> {
            val value = requireNotNull(dto.value) { "amount.value is required" }
            // Stored as NUMERIC(19,4): a finer amount would be rounded silently, so refuse it.
            require(value.stripTrailingZeros().scale() <= MAX_SCALE) {
                "amounts carry at most $MAX_SCALE decimal places"
            }
            RestrictionAmount.Limited(value, currency(dto.currency, "amount.currency"))
        }
        else -> throw IllegalArgumentException("amount.type must be FULL or LIMITED")
    }

    private fun currency(value: String?, field: String): CurrencyCode =
        CurrencyCode.of(requireNotNull(value) { "$field is required" })

    private inline fun <reified E : Enum<E>> enumOf(value: String?, field: String): E =
        enumValues<E>().firstOrNull { it.name == value }
            ?: throw IllegalArgumentException("$field must be one of ${enumValues<E>().joinToString()}")

    private fun parseUuid(value: String, field: String): UUID =
        runCatching { UUID.fromString(value) }.getOrElse { throw IllegalArgumentException("$field must be a UUID") }

    companion object {
        const val SCHEMA_VERSION = 1
        private const val MAX_SCALE = 4
    }
}
