// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.read

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.clients.account.read.AccountReadApi
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.util.UUID

// Downstream banking-service reads (ADR-0195 step 2), mirroring agent-service's ServiceClients
// pattern exactly: MP Rest Client interfaces returning raw JsonNode (the tools pass it straight
// through), M2M-authenticated via OidcClientRequestReactiveFilter (client-credentials, same
// `openbank-services`-shaped principal the downstream @Authorize checks already grant reads to).
// Each downstream endpoint + its @Authorize action is cited in the KDoc it backs (RealAccountReadPort).

/**
 * account-service reads. The operations are the READ-ONLY subset [AccountReadApi] of the client GENERATED
 * from account-service's own `openapi.yaml` (`openbank-client-account`, ADR-0319, #13169, #16600): this
 * client never declares the `Accounts` tag's write operations, so the propose-only gate's inherited
 * baseline is empty. This interface only attaches what is specific to this consumer. Never call the generated operations directly: go through [AccountDirectory], which reads the
 * answer through the shared `AccountClient` facade. Both reads are `@Authorize(account.read)` downstream:
 * `GET /api/v1/accounts/iban/{iban}` (resource=#iban) and `GET /api/v1/accounts/{accountId}`
 * (resource=#accountId) - the latter is used by [RealPaymentConfirmationReadPort] to recover the debtor's
 * IBAN from a domestic payment, which carries only the internal `debtorAccountId`.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
interface AccountServiceClient : AccountReadApi

@RegisterRestClient(configKey = "balance-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/balances")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface BalanceServiceClient {
    /** `GET /api/v1/balances/{accountId}`. */
    @GET
    @Path("/{accountId}")
    fun getBalances(@PathParam("accountId") accountId: String): JsonNode
}

@RegisterRestClient(configKey = "transaction-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486 batch 7: minted by the NAMED oidc-client `m2m` - Keycloak client `openbank-mcp` (ROLE_API
// only). transaction-service grants it transaction.list (mcp-anonymous: query.transaction.readonly).
@OidcClientFilter("m2m")
@Path("/api/v1/transactions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface TransactionServiceClient {
    /** `GET /api/v1/transactions?accountId=&limit=&cursor=`. */
    @GET
    fun listTransactions(
        @QueryParam("accountId") accountId: String,
        @QueryParam("limit") @DefaultValue("20") limit: Int,
        @QueryParam("cursor") cursor: String?,
    ): JsonNode
}

@RegisterRestClient(configKey = "statement-service")
@RegisterProvider(McpDownstreamFaultMapper::class)
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486 batch 8: minted by the NAMED oidc-client `m2m` - Keycloak client `openbank-mcp` (ROLE_API only).
// statement-service grants it nothing: no charter holds query.statement.readonly, so get_statement is
// refused by the MCP gate before this client is reached (McpMachineGrantCharterAlignmentTest).
@OidcClientFilter("m2m")
@Path("/api/v1/statements")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface StatementServiceClient {
    /** `GET /api/v1/statements/{accountId}` — `@Authorize(statement.list, resource=#accountId)`. */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "read breaker+bulkhead, no retry: McpDownstreamResilience")
    @CircuitBreaker(
        requestVolumeThreshold = ResilienceProfiles.Read.CB_REQUEST_VOLUME_THRESHOLD,
        failureRatio = ResilienceProfiles.Read.CB_FAILURE_RATIO,
        delay = ResilienceProfiles.Read.CB_DELAY_MS,
        successThreshold = ResilienceProfiles.Read.CB_SUCCESS_THRESHOLD,
        failOn = [McpDownstreamFault::class, ProcessingException::class],
    )
    @Bulkhead(ResilienceProfiles.Read.BULKHEAD)
    @GET
    @Path("/{accountId}")
    fun listStatements(@PathParam("accountId") accountId: UUID): JsonNode

    /**
     * `GET /api/v1/statements/{accountId}/{currency}/{legalSequence}/summary` —
     * `@Authorize(statement.read, resource=#accountId)`. The JSON twin of the existing
     * camt.053/MT940/PDF `render` endpoint, added by this PR (statement-service `StatementResource`)
     * because none of those three formats is something a calling model can reason over directly.
     */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "read breaker+bulkhead, no retry: McpDownstreamResilience")
    @CircuitBreaker(
        requestVolumeThreshold = ResilienceProfiles.Read.CB_REQUEST_VOLUME_THRESHOLD,
        failureRatio = ResilienceProfiles.Read.CB_FAILURE_RATIO,
        delay = ResilienceProfiles.Read.CB_DELAY_MS,
        successThreshold = ResilienceProfiles.Read.CB_SUCCESS_THRESHOLD,
        failOn = [McpDownstreamFault::class, ProcessingException::class],
    )
    @Bulkhead(ResilienceProfiles.Read.BULKHEAD)
    @GET
    @Path("/{accountId}/{currency}/{legalSequence}/summary")
    fun statementSummary(
        @PathParam("accountId") accountId: UUID,
        @PathParam("currency") currency: String,
        @PathParam("legalSequence") legalSequence: Long,
    ): JsonNode
}

@RegisterRestClient(configKey = "sepa-payment-service")
@RegisterProvider(McpDownstreamFaultMapper::class)
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486 batch 7: minted by the NAMED oidc-client `m2m` - Keycloak client `openbank-mcp` (ROLE_API
// only). sepa-payment grants it NOTHING: no charter holds query.payment_confirmation.readonly, so
// the MCP gate already refuses get_payment_confirmation and the upstream now agrees.
@OidcClientFilter("m2m")
@Path("/api/v1/sepa-payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface SepaPaymentServiceClient {
    /** `GET /api/v1/sepa-payments/{paymentId}` — `@Authorize(sepaPayment.read, resource=#paymentId)`. */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "read breaker+bulkhead, no retry: McpDownstreamResilience")
    @CircuitBreaker(
        requestVolumeThreshold = ResilienceProfiles.Read.CB_REQUEST_VOLUME_THRESHOLD,
        failureRatio = ResilienceProfiles.Read.CB_FAILURE_RATIO,
        delay = ResilienceProfiles.Read.CB_DELAY_MS,
        successThreshold = ResilienceProfiles.Read.CB_SUCCESS_THRESHOLD,
        failOn = [McpDownstreamFault::class, ProcessingException::class],
    )
    @Bulkhead(ResilienceProfiles.Read.BULKHEAD)
    @GET
    @Path("/{paymentId}")
    fun getPayment(@PathParam("paymentId") paymentId: UUID): JsonNode
}

@RegisterRestClient(configKey = "domestic-payment-service")
@RegisterProvider(McpDownstreamFaultMapper::class)
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486 batch 7: minted by the NAMED oidc-client `m2m` - Keycloak client `openbank-mcp` (ROLE_API
// only). domestic-payment grants it NOTHING, for the same reason as SepaPaymentServiceClient.
@OidcClientFilter("m2m")
@Path("/api/v1/domestic-payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface DomesticPaymentServiceClient {
    /**
     * `GET /api/v1/domestic-payments/{paymentId}` —
     * `@Authorize(domestic-payment.read, resource=#paymentId)`.
     */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "read breaker+bulkhead, no retry: McpDownstreamResilience")
    @CircuitBreaker(
        requestVolumeThreshold = ResilienceProfiles.Read.CB_REQUEST_VOLUME_THRESHOLD,
        failureRatio = ResilienceProfiles.Read.CB_FAILURE_RATIO,
        delay = ResilienceProfiles.Read.CB_DELAY_MS,
        successThreshold = ResilienceProfiles.Read.CB_SUCCESS_THRESHOLD,
        failOn = [McpDownstreamFault::class, ProcessingException::class],
    )
    @Bulkhead(ResilienceProfiles.Read.BULKHEAD)
    @GET
    @Path("/{paymentId}")
    fun getPayment(@PathParam("paymentId") paymentId: UUID): JsonNode
}
