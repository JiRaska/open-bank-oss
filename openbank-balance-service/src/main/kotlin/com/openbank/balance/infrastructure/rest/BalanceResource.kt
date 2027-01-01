// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.CreditAccountCommand
import com.openbank.balance.application.port.`in`.DebitAccountCommand
import com.openbank.balance.application.port.`in`.GetBalanceQuery
import com.openbank.balance.application.port.`in`.InitializeBalanceCommand
import com.openbank.balance.application.port.`in`.PlaceHoldCommand
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.`in`.SetOverdraftLimitCommand
import com.openbank.balance.infrastructure.SyntheticHoldScope
import com.openbank.balance.infrastructure.client.AccountServiceClient
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.money.Money
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.math.BigDecimal
import java.util.UUID

/**
 * Access control (K7 / ADR-0018): balance-service moves value, so **no endpoint is `@PermitAll`**.
 * Reads are open to service callers + viewers/operators; money-moving writes (hold/credit/debit/
 * initialize) are restricted to the service identity used by the transaction saga and account
 * onboarding plus human operators; initialise accepts only zero figures from any caller; the overdraft-limit override is restricted to supervisor/admin
 * (limit overrides are a supervisory action per [Roles.SUPERVISOR]). Enforced by Quarkus OIDC and
 * locked by `BalanceSecurityContractTest`.
 *
 * Authz migration (ADR-0034 Phase 5, issue #266): every endpoint now carries a resource-scoped
 * [Authorize] OPA check on top of its coarse [RolesAllowed] gate — `AUTHZ_ENFORCE=true` in gitops
 * means a denied decision now short-circuits with 403 (no longer advisory-only). Both checks must
 * pass, per the libs authz contract, so OPA strengthens rather than replaces RBAC. See
 * `openbank-infra/gitops/components/balances/gen-balance-opa-bundle.sh` for the composed policy and
 * the verified in-repo M2M caller map (residual risk: OPA cannot distinguish between SERVICE callers
 * beyond ROLE_API, so `balance.credit`/`balance.debit` admit any ROLE_API caller, not just
 * the one verified caller, settlement-service).
 *
 * Customer ownership (A1 / issue #628): if X-Customer-Party-Id is present (set by customer-edge for
 * retail sessions), GET endpoints verify the account belongs to that party before returning data.
 * A mismatched or missing account returns 404 — not 403 — so the endpoint is not an existence oracle.
 *
 * Fail closed on a customer-acting caller (#17816): the header's ABSENCE is not evidence that the
 * caller is not acting for a customer. Whether it is comes from the verified token: a caller in
 * [CUSTOMER_ACTING_CALLERS] reads only on a customer's behalf, so without the header it gets the
 * same 404 a non-owner gets. Staff sessions and the named machine readers (statement, billing,
 * tax-reporting, ...) keep reading by account id, as their OPA grants already decide. Customer
 * tokens themselves never reach this resource: the customers realm is accepted only on the
 * separate `/api/v1/mcp-balances` tenant, which checks ownership unconditionally.
 */
@Path("/api/v1/balances")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class BalanceResource(private val svc: BalanceUseCase, private val accountClient: AccountServiceClient) {

    @Inject
    lateinit var identity: SecurityIdentity

    @Inject
    lateinit var syntheticHoldScope: SyntheticHoldScope

    companion object {
        private const val CUSTOMER_PARTY_HEADER = "X-Customer-Party-Id"

        /** Verified service-accounts that read balances only on a customer's behalf (#17816). */
        internal val CUSTOMER_ACTING_CALLERS = setOf("service-account-openbank-edge")
        private val NOT_FOUND: Response = Response.status(404)
            .entity("""{"error":"not found"}""").type(MediaType.APPLICATION_JSON).build()
    }

    /** 404 when the read must not proceed for this caller, else `null` (#628, #17816). */
    private suspend fun ownershipRefusal(accountId: UUID, customerPartyId: UUID?): Response? {
        if (customerPartyId == null) {
            return if (ServiceAccountIdentity.isOneOf(identity, CUSTOMER_ACTING_CALLERS)) NOT_FOUND else null
        }
        val ownerPartyId = accountClient.getPartyId(accountId)
        return if (ownerPartyId == null || ownerPartyId != customerPartyId) NOT_FOUND else null
    }

    @GET
    @Path("/{accountId}")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.read", resource = "#accountId")
    suspend fun getBalances(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerPartyId)?.let { return it }
        return Response.ok(mapOf("balances" to svc.getBalances(accountId))).build()
    }

    @GET
    @Path("/{accountId}/{currency}")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.read", resource = "#accountId")
    suspend fun getBalance(
        @PathParam("accountId") accountId: UUID,
        @PathParam("currency") currency: String,
        // Optional point-in-time read: end-of-day booked balance as of this date (ISO-8601). Omit for
        // the current live balance. Statement period-close uses it to anchor opening/closing balances.
        @QueryParam("asOf") asOf: java.time.LocalDate?,
        @HeaderParam(CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerPartyId)?.let { return it }
        return Response.ok(svc.getBalance(GetBalanceQuery(accountId, currency, asOf))).build()
    }

    /**
     * Active holds against the account. This GET is what agent-service's `get_balance_holds`
     * MCP read tool has called since it was registered — the dispatch pointed at a path only
     * POST (placeHold) served, so every assistant read of holds was refused; the endpoint and
     * the tool are one contract and ship together. Released and expired holds are omitted —
     * a caller auditing history reads the ledger projection, not the reservation table.
     */
    @GET
    @Path("/{accountId}/holds")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.read", resource = "#accountId")
    suspend fun listHolds(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerPartyId)?.let { return it }
        return Response.ok(mapOf("holds" to svc.listHolds(accountId))).build()
    }

    @POST
    @Path("/{accountId}/holds")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.hold", resource = "#accountId")
    suspend fun placeHold(@PathParam("accountId") accountId: UUID, body: PlaceHoldRequest?): Response =
        Response.status(201).entity(svc.placeHold(body.toHoldCommand(accountId, synthetic = false))).build()

    @DELETE
    @Path("/holds/{holdId}")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.holdRelease", resource = "#holdId")
    suspend fun releaseHold(@PathParam("holdId") holdId: UUID): Response {
        val command = ReleaseHoldCommand(holdId, syntheticAccountIds = syntheticHoldScope.releaseAccounts(identity))
        return Response.ok(svc.releaseHold(command)).build()
    }

    @POST
    @Path("/{accountId}/credit")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.credit", resource = "#accountId")
    suspend fun credit(@PathParam("accountId") accountId: UUID, body: BalanceOperationRequest?): Response {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(body) { "request body is required" }
        val amount = Money.parseInbound(body.amount, body.currency)
        return Response.ok(svc.credit(CreditAccountCommand(accountId, amount, body.referenceId))).build()
    }

    @POST
    @Path("/{accountId}/debit")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.debit", resource = "#accountId")
    suspend fun debit(@PathParam("accountId") accountId: UUID, body: BalanceOperationRequest?): Response {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(body) { "request body is required" }
        val amount = Money.parseInbound(body.amount, body.currency)
        return Response.ok(svc.debit(DebitAccountCommand(accountId, amount, body.referenceId))).build()
    }

    @POST
    @Path("/{accountId}/initialize")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "balance.initialize", resource = "#accountId")
    suspend fun initialize(@PathParam("accountId") accountId: UUID, body: InitializeRequest?): Response {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(body) { "request body is required" }
        val initialAmount = Money.parseInbound(body.initialAmount ?: BigDecimal.ZERO, body.currency, "initialAmount")
        val limit = Money.parseInbound(
            body.arrangedOverdraftLimit ?: BigDecimal.ZERO,
            body.currency,
            "arrangedOverdraftLimit",
        )
        // Initialise only opens an empty pocket. Funds arrive through booked movements and the
        // overdraft limit through its own supervisory operation, so neither is settable here.
        require(initialAmount.amount.signum() == 0) { "initialAmount must be zero" }
        require(limit.amount.signum() == 0) { "arrangedOverdraftLimit must be zero" }
        val balance = svc.initializeBalance(InitializeBalanceCommand(accountId, initialAmount, limit))
        return Response.status(201).entity(balance).build()
    }

    @PUT
    @Path("/{accountId}/{currency}/overdraft-limit")
    @RolesAllowed(Roles.SUPERVISOR, Roles.ADMIN)
    @Authorize(action = "balance.overdraftLimit", resource = "#accountId")
    suspend fun setOverdraftLimit(
        @PathParam("accountId") accountId: UUID,
        @PathParam("currency") currency: String,
        body: OverdraftLimitRequest?,
    ): Response {
        requireNotNull(body) { "request body is required" }
        val limit = Money.parseInbound(body.arrangedOverdraftLimit, currency, "arrangedOverdraftLimit")
        return Response.ok(svc.setOverdraftLimit(SetOverdraftLimitCommand(accountId, limit))).build()
    }
}

// amount/currency are nullable so an absent one is a 400 naming the field (Money.parseInbound),
// not a Jackson binding failure.
data class PlaceHoldRequest(
    val amount: BigDecimal? = null,
    val currency: String? = null,
    val reason: String,
    val referenceId: String,
    val ttlSeconds: Long? = null,
)
data class BalanceOperationRequest(
    val amount: BigDecimal? = null,
    val currency: String? = null,
    val referenceId: String,
)
data class InitializeRequest(
    val currency: String? = null,
    val initialAmount: BigDecimal? = null,
    val arrangedOverdraftLimit: BigDecimal? = null,
)
data class OverdraftLimitRequest(val arrangedOverdraftLimit: BigDecimal? = null)

@Path("/api/v1/balances")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class BalanceSyntheticHoldResource(
    private val svc: BalanceUseCase,
    private val syntheticHoldScope: SyntheticHoldScope,
    private val identity: SecurityIdentity,
) {
    @POST
    @Path("/{accountId}/holds/synthetic")
    @RolesAllowed(Roles.API)
    @Authorize(action = "balance.hold", resource = "#accountId")
    suspend fun placeSyntheticHold(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        body: PlaceHoldRequest?,
    ): Response {
        if (!syntheticHoldScope.enabled || accountId !in syntheticHoldScope.releaseAccounts(identity)) {
            throw ForbiddenException("Synthetic reservation is outside the configured scope")
        }
        val command = body.toHoldCommand(accountId, synthetic = true)
        require(idempotencyKey == command.referenceId) { "Idempotency-Key must equal the transaction reference" }
        val hold = svc.placeHold(command)
        return Response.status(Response.Status.CREATED).entity(hold).build()
    }
}

private fun SyntheticHoldScope.releaseAccounts(identity: SecurityIdentity): Set<UUID> =
    accountIds.takeIf { it.isNotEmpty() && ServiceAccountIdentity.verifiedClientId(identity) == "openbank-transaction" }
        .orEmpty()

private fun PlaceHoldRequest?.toHoldCommand(accountId: UUID, synthetic: Boolean): PlaceHoldCommand {
    requireNotNull(this) { "request body is required" }
    // Parse exact currency minor units before checking reservation idempotency (#11604).
    val parsedAmount = Money.parseInbound(amount, currency)
    if (synthetic) {
        require(parsedAmount.currency.code == "CZK") { "Synthetic reservation must be in CZK" }
        require(UUID.fromString(referenceId).toString() == referenceId) {
            "Synthetic reservation requires a canonical transaction reference"
        }
        require(reason == "payment $referenceId") { "Synthetic reservation requires a payment hold" }
    }
    return PlaceHoldCommand(accountId, parsedAmount, reason, referenceId, ttlSeconds, synthetic = synthetic)
}
