// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.AddPocketCommand
import com.openbank.account.application.port.`in`.ClearSavingsGoalCommand
import com.openbank.account.application.port.`in`.CloseAccountCommand
import com.openbank.account.application.port.`in`.ClosePocketCommand
import com.openbank.account.application.port.`in`.FreezeAccountCommand
import com.openbank.account.application.port.`in`.GetAccountByIbanQuery
import com.openbank.account.application.port.`in`.GetAccountQuery
import com.openbank.account.application.port.`in`.ListAccountsQuery
import com.openbank.account.application.port.`in`.ListActiveAccountsQuery
import com.openbank.account.application.port.`in`.ListPocketsQuery
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.`in`.RenameAccountCommand
import com.openbank.account.application.port.`in`.ResolvePocketQuery
import com.openbank.account.application.port.`in`.SearchAccountsQuery
import com.openbank.account.application.port.`in`.UnfreezeAccountCommand
import com.openbank.account.application.port.`in`.UpdateSavingsGoalCommand
import com.openbank.account.application.port.out.AccountStandingAnswerMetrics
import com.openbank.account.application.port.out.StandingAnswer
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.application.usecase.PROTECTED_ACCOUNT_KEY_PREFIX
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.infrastructure.rest.dto.AccountBalanceResponse
import com.openbank.account.infrastructure.rest.dto.AccountResponse
import com.openbank.account.infrastructure.rest.dto.AccountRestrictionReason
import com.openbank.account.infrastructure.rest.dto.AccountStandingReason
import com.openbank.account.infrastructure.rest.dto.AccountStandingResponse
import com.openbank.account.infrastructure.rest.dto.AddPocketRequest
import com.openbank.account.infrastructure.rest.dto.CloseAccountRequest
import com.openbank.account.infrastructure.rest.dto.FreezeAccountRequest
import com.openbank.account.infrastructure.rest.dto.OpenAccountRequest
import com.openbank.account.infrastructure.rest.dto.PocketResolutionResponse
import com.openbank.account.infrastructure.rest.dto.PocketResponse
import com.openbank.account.infrastructure.rest.dto.ProductRevisionPinResponse
import com.openbank.account.infrastructure.rest.dto.RenameAccountRequest
import com.openbank.account.infrastructure.rest.dto.SavingsGoalRequest
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.domain.money.CurrencyCode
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
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.net.URI
import java.time.Duration
import java.util.UUID

/**
 * Access control (K7 / ADR-0018): account-service exposes account, balance and pocket data, so
 * **no endpoint may be `@PermitAll`/unauthenticated**. The reads were previously `@PermitAll` — a
 * money-path information-disclosure exposure — now gated to service callers (payment routing reads
 * pocket/balance) plus viewers/operators/admin. Mutations (open/close/freeze/pocket lifecycle) stay
 * operator/admin. Roles come from [Roles] (not raw strings). Enforced by Quarkus OIDC and locked by
 * AccountSecurityContractTest.
 */
private const val ACCOUNTS_PATH = "/api/v1/accounts"
private const val IDEMPOTENCY_SERVICE = "account-service"

@Path("/api/v1/accounts")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Accounts", description = "Account management")
class AccountResource(
    private val accountUseCase: AccountUseCase,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
    private val restrictionStandingService: AccountRestrictionStandingService,
    @ConfigProperty(name = "openbank.account.restriction.standing-freshness", defaultValue = "PT5M")
    private val restrictionFreshness: Duration,
) {

    // OIDC identity is taken from the CDI request-scoped SecurityIdentity, NOT the
    // JAX-RS @Context SecurityContext. In a Kotlin `suspend` resource method the
    // @Context principal does not reliably resolve to the bearer JsonWebToken,
    // whereas SecurityIdentity is carried across the coroutine dispatch by
    // smallrye-context-propagation.
    @Inject
    lateinit var identity: SecurityIdentity

    @Inject
    lateinit var customerContext: CustomerContextResolver

    @Inject
    lateinit var standingAnswers: AccountStandingAnswerMetrics

    /**
     * Customer-mediated ownership guard — defense-in-depth for the edge IDOR fix (security finding A1).
     * The customer-edge proxies customer reads with its operator M2M token but tags the call with the
     * caller's party via `X-Customer-Party-Id` ([CustomerContext.HEADER]). When that header is present the account MUST belong
     * to that party. Whether a call is made FOR a customer comes from the verified caller, not from the
     * header's presence (#17843): a customer-acting client without the header is refused like a
     * non-owner, while staff and named machine readers keep their OPA-decided reach. Returns 404 (not
     * 403) so a customer-scoped caller cannot use the endpoint as an account-existence oracle.
     * Owner-only, matching the edge's check. `null` return = allowed.
     */
    private suspend fun ownershipRefusal(accountId: UUID, scope: CustomerScope, knownOwner: UUID? = null): Response? {
        if (scope == CustomerScope.Unscoped) return null
        if (scope == CustomerScope.MissingCustomer) return accountNotFound()
        val owner = knownOwner ?: accountUseCase.getAccount(GetAccountQuery(accountId)).partyId
        return if (scope.permits(owner)) null else accountNotFound()
    }

    private fun accountNotFound(): Response =
        Response.status(Response.Status.NOT_FOUND).entity(mapOf("error" to "Account not found")).build()

    @POST
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.create")
    @Operation(summary = "Open a new account")
    suspend fun openAccount(
        request: OpenAccountRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        // Declared nullable on purpose (#3104): JAX-RS injects null for an absent header, and the
        // non-nullable type only decided where the NPE landed — a 500 that tells the caller the
        // server broke. libs-runtime maps IllegalArgumentException to 400.
        requireNotNull(idempotencyKey) { "Idempotency-Key header is required" }
        // The protected-account opening owns this namespace; a public caller must not pre-occupy
        // the key a protected-account request will open under.
        require(!idempotencyKey.startsWith(PROTECTED_ACCOUNT_KEY_PREFIX, ignoreCase = true)) {
            "Idempotency-Key prefix '$PROTECTED_ACCOUNT_KEY_PREFIX' is reserved"
        }
        // #10916: the key is bound to this request's fingerprint and claimed ATOMICALLY before any
        // side effect runs — a different body under the same key answers 409 IDEMPOTENCY_KEY_REUSED,
        // a concurrent duplicate answers 409 IDEMPOTENCY_REQUEST_IN_PROGRESS.
        // Keys are per service and caller: another principal reusing this key is a different key.
        val scope = IdempotencyScope(IDEMPOTENCY_SERVICE, identity.principal.name)
        val requestHash = RequestFingerprints.of(objectMapper, "POST", ACCOUNTS_PATH, request)
        when (
            val reservation = idempotencyStore.reserve(
                scope,
                idempotencyKey,
                requestHash,
                IdempotencyStore.DEFAULT_IN_FLIGHT_TTL_SECONDS,
            )
        ) {
            is ReserveResult.Replay -> return Response.status(reservation.record.statusCode)
                .entity(reservation.record.responseBody)
                .header("X-Idempotency-Replayed", "true")
                .build()
            ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()
            ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()
            ReserveResult.Reserved -> Unit
        }

        var opened = false
        val account = try {
            accountUseCase.openAccount(request.toCommand(idempotencyKey, requestHash, operatorId()))
                .also { opened = true }
        } finally {
            // Any failure (the exception propagates unchanged) frees the in-flight marker so a
            // retry of the same request can run instead of answering IN_PROGRESS for 5 minutes.
            // Shielded from cancellation and never rethrows: a release failure must not mask the
            // original exception that made release necessary, and a cancelled caller must not
            // abandon the release mid-flight and leave the key stuck IN_PROGRESS for its full TTL.
            if (!opened) {
                withContext(NonCancellable) {
                    runCatching { idempotencyStore.release(scope, idempotencyKey, requestHash) }
                        .onFailure { Log.warn("Failed to release idempotency key after create failure", it) }
                }
            }
        }
        val responseBody = account.toResponse()
        val json = objectMapper.writeValueAsString(responseBody)
        idempotencyStore.save(
            scope,
            idempotencyKey,
            requestHash,
            201,
            json,
            IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS,
        )

        return Response.created(URI.create("/api/v1/accounts/${account.id}"))
            .entity(responseBody)
            .build()
    }

    @GET
    @Path("/{accountId}")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "Get account by ID")
    suspend fun getAccount(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val account = accountUseCase.getAccount(GetAccountQuery(accountId))
        ownershipRefusal(account.id, customerContext.scope(customerPartyId), account.partyId)?.let { return it }
        return Response.ok(account.toRestrictionAwareResponse()).header("Cache-Control", "no-store").build()
    }

    @GET
    @Path("/iban/{iban}")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#iban")
    @Operation(summary = "Get account by IBAN")
    suspend fun getAccountByIban(
        @PathParam("iban") iban: String,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val account = accountUseCase.getAccountByIban(GetAccountByIbanQuery(iban))
        ownershipRefusal(account.id, customerContext.scope(customerPartyId), account.partyId)?.let { return it }
        return Response.ok(account.toRestrictionAwareResponse()).header("Cache-Control", "no-store").build()
    }

    @GET
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.list")
    @Operation(summary = "List accounts for a party")
    suspend fun listAccounts(
        @QueryParam("partyId") partyId: UUID?,
        @QueryParam("limit") @DefaultValue("20") limit: Int,
        @QueryParam("cursor") cursor: String?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        if (partyId == null) return Response.status(400).entity(mapOf("error" to "partyId is required")).build()
        // A customer-scoped caller lists only its own party; any other partyId (or a missing header)
        // answers 404 without touching the use case, matching the per-account routes.
        if (!customerContext.scope(customerPartyId).permits(partyId)) return accountNotFound()
        val page = accountUseCase.listAccounts(ListAccountsQuery(partyId, limit, cursor))
        return Response.ok(page.toRestrictionAwareResponse()).header("Cache-Control", "no-store").build()
    }

    @GET
    @Path("/search")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.search")
    @Operation(summary = "Search accounts by IBAN fragment (trigram), cursor-paginated")
    suspend fun searchAccounts(
        @QueryParam("q") q: String?,
        @QueryParam("limit") @DefaultValue("20") limit: Int,
        @QueryParam("cursor") cursor: String?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        if (q.isNullOrBlank()) {
            return Response.status(400).entity(mapOf("error" to "q is required")).build()
        }
        val scope = customerContext.scope(customerPartyId)
        if (scope == CustomerScope.MissingCustomer) return accountNotFound()
        // A customer-scoped search is restricted IN THE QUERY to its own party, so the page and its
        // pagination (hasNextPage, cursor) never derive from another party's accounts.
        val ownParty = (scope as? CustomerScope.Customer)?.partyId
        val page = accountUseCase.searchAccounts(SearchAccountsQuery(q, limit, cursor, ownParty))
        return Response.ok(page.toRestrictionAwareResponse()).header("Cache-Control", "no-store").build()
    }

    // ADR-0143: the fleet-wide "list every billable account" read billing-service's cycle
    // scheduler discovers its batch from. Deliberately NOT customer-facing: no partyId scoping
    // header, staff/service roles only, page size capped in the use-case. The literal /active
    // segment wins over the /{accountId} template per JAX-RS matching, so no route ambiguity.
    @GET
    @Path("/active")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.list")
    @Operation(summary = "List all ACTIVE accounts fleet-wide, cursor-paginated (billing discovery)")
    suspend fun listActiveAccounts(
        @QueryParam("limit") @DefaultValue("100") limit: Int,
        @QueryParam("cursor") cursor: String?,
    ): Response {
        val page = accountUseCase.listActiveAccounts(ListActiveAccountsQuery(limit, cursor))
        return Response.ok(page.toRestrictionAwareResponse()).header("Cache-Control", "no-store").build()
    }

    @GET
    @Path("/{accountId}/balance")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "Get account balance")
    suspend fun getBalance(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        @QueryParam("currency") currency: String? = null,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val balance = accountUseCase.getBalance(accountId, currency?.let(CurrencyCode::of))
        return Response.ok(
            AccountBalanceResponse(
                accountId = balance.accountId,
                availableBalance = balance.available,
                currentBalance = balance.booked,
                reservedBalance = balance.reserved,
                pendingBalance = balance.pending,
                currencyCode = balance.currency,
                lastUpdatedAt = balance.updatedAt,
            ),
        ).build()
    }

    @GET
    @Path("/{accountId}/pockets")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "List currency pockets of an account")
    suspend fun listPockets(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val pockets = accountUseCase.listPockets(ListPocketsQuery(accountId))
        return Response.ok(mapOf("pockets" to pockets.map { it.toResponse() })).build()
    }

    @POST
    @Path("/{accountId}/pockets")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.update", resource = "#accountId")
    @Operation(summary = "Add a currency pocket to an account")
    suspend fun addPocket(
        @PathParam("accountId") accountId: UUID,
        request: AddPocketRequest,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        // Customer self-service (ADR-0104): when the edge forwards the party header, the
        // pocket must belong to that party and the customer is the audited actor.
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val pocket = accountUseCase.addPocket(
            AddPocketCommand(
                accountId = accountId,
                currency = CurrencyCode.of(request.currencyCode),
                requestedBy = customerPartyId ?: operatorId(),
            ),
        )
        return Response.status(201).entity(pocket.toResponse()).build()
    }

    @DELETE
    @Path("/{accountId}/pockets/{currency}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.update", resource = "#accountId")
    @Operation(summary = "Close a currency pocket")
    suspend fun closePocket(
        @PathParam("accountId") accountId: UUID,
        @PathParam("currency") currency: String,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val pocket = accountUseCase.closePocket(
            ClosePocketCommand(
                accountId = accountId,
                currency = CurrencyCode.of(currency),
                requestedBy = customerPartyId ?: operatorId(),
            ),
        )
        return Response.ok(pocket.toResponse()).build()
    }

    @PUT
    @Path("/{accountId}/goal")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.update", resource = "#accountId")
    @Operation(summary = "Set or replace the account's savings goal (ADR-0153)")
    suspend fun updateSavingsGoal(
        @PathParam("accountId") accountId: UUID,
        request: SavingsGoalRequest,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val account = accountUseCase.updateSavingsGoal(
            UpdateSavingsGoalCommand(
                accountId = accountId,
                name = request.name,
                targetMinorUnits = request.targetMinorUnits,
                targetDate = request.targetDate,
                requestedBy = customerPartyId ?: operatorId(),
            ),
        )
        return Response.ok(account.toResponse()).build()
    }

    @DELETE
    @Path("/{accountId}/goal")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.update", resource = "#accountId")
    @Operation(summary = "Clear the account's savings goal (ADR-0153)")
    suspend fun clearSavingsGoal(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val account = accountUseCase.clearSavingsGoal(
            ClearSavingsGoalCommand(accountId = accountId, requestedBy = customerPartyId ?: operatorId()),
        )
        return Response.ok(account.toResponse()).build()
    }

    @PATCH
    @Path("/{accountId}/nickname")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.update", resource = "#accountId")
    @Operation(summary = "Set or clear the account's customer-chosen display label")
    suspend fun renameAccount(
        @PathParam("accountId") accountId: UUID,
        request: RenameAccountRequest,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val account = accountUseCase.renameAccount(
            RenameAccountCommand(
                accountId = accountId,
                nickname = request.nickname,
                requestedBy = customerPartyId ?: operatorId(),
            ),
        )
        return Response.ok(account.toResponse()).build()
    }

    @GET
    @Path("/{accountId}/pockets/resolve")
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "Resolve which pocket settles a payment in a given currency")
    suspend fun resolvePocket(
        @PathParam("accountId") accountId: UUID,
        @QueryParam("currency") currency: String?,
        @QueryParam("policy") @DefaultValue("CONVERT_TO_PRIMARY") policy: String,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        // #3104 — absent `currency` used to reach CurrencyCode.of(null) and answer 500.
        requireNotNull(currency) { "query parameter 'currency' is required" }
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val resolution = accountUseCase.resolvePocket(
            ResolvePocketQuery(
                accountId = accountId,
                paymentCurrency = CurrencyCode.of(currency),
                policy = com.openbank.account.domain.model.MissingPocketPolicy.valueOf(policy),
            ),
        )
        return Response.ok(resolution.toResponse()).build()
    }

    @POST
    @Path("/{accountId}/close")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.close", resource = "#accountId")
    @Operation(summary = "Close an account")
    suspend fun closeAccount(
        @PathParam("accountId") accountId: UUID,
        request: CloseAccountRequest,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        ownershipRefusal(accountId, customerContext.scope(customerPartyId))?.let { return it }
        val account = accountUseCase.closeAccount(
            CloseAccountCommand(
                accountId = accountId,
                reason = request.reason,
                requestedBy = customerPartyId ?: operatorId(),
            ),
        )
        return Response.ok(account.toResponse()).build()
    }

    @POST
    @Path("/{accountId}/freeze")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.freeze", resource = "#accountId")
    @Operation(summary = "Freeze an account")
    suspend fun freezeAccount(@PathParam("accountId") accountId: UUID, request: FreezeAccountRequest): Response {
        val account = accountUseCase.freezeAccount(
            FreezeAccountCommand(
                accountId = accountId,
                reason = request.reason,
                requestedBy = operatorId(),
            ),
        )
        return Response.ok(account.toResponse()).build()
    }

    @POST
    @Path("/{accountId}/unfreeze")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.unfreeze", resource = "#accountId")
    @Operation(summary = "Unfreeze an account")
    suspend fun unfreezeAccount(@PathParam("accountId") accountId: UUID, request: FreezeAccountRequest): Response {
        val account = accountUseCase.unfreezeAccount(
            UnfreezeAccountCommand(
                accountId = accountId,
                reason = request.reason,
                requestedBy = operatorId(),
            ),
        )
        return Response.ok(account.toResponse()).build()
    }

    private suspend fun com.openbank.account.domain.model.Account.toRestrictionAwareResponse(): AccountResponse {
        val restriction = restrictionStandingService.standing(id, partyId, restrictionFreshness).standing
        val response = toResponse()
        val answered = response.copy(standing = response.standing.withRestriction(restriction))
        val answer = if (restriction == null) {
            StandingAnswer.Unavailable
        } else {
            StandingAnswer.Known(answered.standing.mayDebit, answered.standing.mayCredit)
        }
        countStandingAnswer(status, answer)
        return answered
    }

    /** Counting is a side effect of the read: a metric that fails is logged and the read is answered. */
    @Suppress("TooGenericExceptionCaught")
    private fun countStandingAnswer(status: AccountStatus, answer: StandingAnswer) {
        try {
            standingAnswers.record(status, answer)
        } catch (failure: Exception) {
            Log.warnf("standing answer was not counted: %s", failure.toString())
        }
    }

    private suspend fun CursorPage<com.openbank.account.domain.model.Account>.toRestrictionAwareResponse():
        CursorPage<AccountResponse> {
        val standings = restrictionStandingService.standings(
            data.map { it.id to it.partyId },
            restrictionFreshness,
        )
        return CursorPage(
            data = data.map { account ->
                val response = account.toResponse()
                response.copy(standing = response.standing.withRestriction(standings[account.id]?.standing))
            },
            pagination = pagination,
        )
    }

    // Single source of the acting operator's identity for audit/requestedBy: the
    // OIDC `sub` claim (a stable Keycloak user id, UUID). Read from the injected
    // SecurityIdentity's principal — for an OIDC bearer that principal is the
    // JsonWebToken, so `.subject` is the raw `sub`. Prefer the UUID subject over
    // principal.name (which Quarkus sets to preferred_username, not a UUID).
    // Fall back to principal.name for non-OIDC identities (e.g. @TestSecurity sets
    // a plain principal whose name is the UUID and exposes no JsonWebToken).
    private fun operatorId(): UUID {
        val principal = identity.principal
        val subject = (principal as? JsonWebToken)?.subject ?: principal?.name
        val parsed = runCatching { UUID.fromString(subject) }.getOrNull()
        if (parsed != null) return parsed

        Log.warn(
            "operatorId: unresolved subject — anonymous=${identity.isAnonymous} " +
                "principalClass=${principal?.javaClass?.name} principalName=${principal?.name} " +
                "subject=$subject roles=${identity.roles}",
        )
        throw WebApplicationException(
            "Authenticated token is missing a usable subject",
            Response.Status.UNAUTHORIZED,
        )
    }
}

private fun com.openbank.account.domain.model.Account.toResponse() = AccountResponse(
    id = id,
    accountNumber = accountNumber.value,
    bookingContext = bookingContext,
    accountType = accountType,
    partyId = partyId,
    productId = productId,
    currencyCode = currency.code,
    status = status,
    openedAt = openedAt,
    closedAt = closedAt,
    goalName = goalName,
    goalTargetMinorUnits = goalTargetMinorUnits,
    goalTargetDate = goalTargetDate,
    nickname = nickname,
    termsVersion = termsVersion,
    termsUrl = termsUrl,
    termsEffectiveFrom = termsEffectiveFrom,
    productRevision = productRevisionPin?.let {
        ProductRevisionPinResponse(
            offeringId = it.offeringId,
            productCode = it.productCode,
            revisionId = it.revisionId,
            revisionNumber = it.revisionNumber,
            contentHash = it.contentHash,
            irRevisionHash = it.irRevisionHash,
            irVersion = it.irVersion,
            pinnedAt = it.pinnedAt,
        )
    },
    standing = standing.let {
        AccountStandingResponse(
            mayDebit = it.mayDebit,
            mayCredit = it.mayCredit,
            reason = it.reason?.let { reason -> AccountStandingReason.valueOf(reason.name) },
        )
    },
)

private fun AccountStandingResponse.withRestriction(restriction: com.openbank.account.domain.model.AccountStanding?) =
    when {
        restriction == null -> AccountStandingResponse(
            mayDebit = false,
            mayCredit = false,
            reason = AccountStandingReason.ACCOUNT_FROZEN,
            restrictionReason = AccountRestrictionReason.ACCOUNT_RESTRICTION_UNKNOWN,
        )
        !restriction.mayDebit -> AccountStandingResponse(
            mayDebit = false,
            mayCredit = mayCredit && restriction.mayCredit,
            reason = AccountStandingReason.ACCOUNT_FROZEN,
            restrictionReason = restriction.reason?.let { AccountRestrictionReason.valueOf(it.name) },
        )
        else -> this
    }

private fun com.openbank.account.domain.model.CurrencyPocket.toResponse() = PocketResponse(
    id = id,
    accountId = accountId,
    currencyCode = currency.code,
    isPrimary = isPrimary,
    status = status,
    openedAt = openedAt,
    closedAt = closedAt,
)

private fun com.openbank.account.domain.model.PocketResolution.toResponse(): PocketResolutionResponse = when (this) {
    is com.openbank.account.domain.model.PocketResolution.UseExisting ->
        PocketResolutionResponse(outcome = "USE_EXISTING", pocketCurrency = pocket.currency.code)
    is com.openbank.account.domain.model.PocketResolution.CreateNew ->
        PocketResolutionResponse(outcome = "CREATE_NEW", pocketCurrency = currency.code)
    is com.openbank.account.domain.model.PocketResolution.ConvertToPrimary ->
        PocketResolutionResponse(
            outcome = "CONVERT_TO_PRIMARY",
            pocketCurrency = primary.currency.code,
            convertFrom = from.code,
        )
    is com.openbank.account.domain.model.PocketResolution.Rejected ->
        PocketResolutionResponse(outcome = "REJECTED", reason = reason)
}

private fun OpenAccountRequest.toCommand(key: String, requestHash: String, operatorId: UUID) = OpenAccountCommand(
    idempotencyKey = key,
    requestHash = requestHash,
    partyId = partyId,
    productId = productId,
    accountType = accountType,
    currency = CurrencyCode.of(currencyCode),
    requestedBy = operatorId,
    legalName = legalName,
    termsVersion = termsVersion,
    termsUrl = termsUrl,
    termsEffectiveFrom = termsEffectiveFrom,
    passportGrantId = passportGrantId,
)
