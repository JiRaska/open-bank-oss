// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.port.out.BookedMovementReadPort
import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.time.LocalDate
import java.util.UUID

/**
 * DIAGNOSTIC read: the ledger postings behind a pocket's booked balance (the dated projection audit).
 * It is NOT a statement entry source - ADR-0035 keeps entries on transaction-service and uses the
 * booked balance as the independent control. Its consumer is statement-service's unbacked-posting
 * check (#17802), which looks for postings that reached a pocket with no customer-facing transaction.
 *
 * Not a customer read. A request carrying `X-Customer-Party-Id` (customer-edge's retail marker)
 * answers 404 outright instead of inheriting the "check ownership only when the header is present"
 * rule of [BalanceResource]; that inherited rule's gap is tracked separately.
 */
@Path("/api/v1/balances")
@Produces(MediaType.APPLICATION_JSON)
class BalanceMovementsResource(
    private val movements: BookedMovementReadPort,
    private val accountingClock: AccountingClock,
) {

    companion object {
        private const val CUSTOMER_PARTY_HEADER = "X-Customer-Party-Id"
        private const val MAX_LIMIT = 1000
        private const val DEFAULT_LIMIT = 500
        private val NOT_FOUND: Response = Response.status(404)
            .entity("""{"error":"not found"}""").type(MediaType.APPLICATION_JSON).build()
        private val BAD_REQUEST: Response = Response.status(400)
            .entity("""{"error":"from and to are required, from <= to"}""").type(MediaType.APPLICATION_JSON).build()
        private val OPEN_DAY: Response = Response.status(400)
            .entity("""{"error":"to must be before the current accounting day"}""").type(MediaType.APPLICATION_JSON)
            .build()
    }

    @GET
    @Path("/{accountId}/{currency}/movements")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    // Own action, not balance.read (#17802 review): OPA grants it only to statement-service's named
    // client and to staff, and vetoes every other machine. ROLE_API stays in @RolesAllowed solely so
    // that one ROLE_API-only machine passes RBAC; see balance_rest_ext.rego.
    @Authorize(action = "balance.movements.read", resource = "#accountId")
    suspend fun listMovements(
        @PathParam("accountId") accountId: UUID,
        @PathParam("currency") currency: String,
        // Nullable on purpose: JAX-RS injects null for an absent parameter, and a non-null Kotlin
        // type would turn that into a 500 instead of the 400 below.
        @QueryParam("from") from: LocalDate?,
        @QueryParam("to") to: LocalDate?,
        @QueryParam("limit") limit: Int?,
        @QueryParam("offset") offset: Int?,
        @HeaderParam(CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): Response {
        if (from == null || to == null || from.isAfter(to)) return BAD_REQUEST
        // Closed days only: offset paging over a day that is still receiving postings can skip or
        // repeat a row between pages, so `to` must be strictly before today's accounting day.
        if (!to.isBefore(accountingClock.today())) return OPEN_DAY
        if (customerPartyId != null) return NOT_FOUND
        val page = movements.listBookedMovements(
            accountId,
            currency,
            from,
            to,
            (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT),
            (offset ?: 0).coerceAtLeast(0),
        )
        return Response.ok(mapOf("movements" to page)).build()
    }
}
