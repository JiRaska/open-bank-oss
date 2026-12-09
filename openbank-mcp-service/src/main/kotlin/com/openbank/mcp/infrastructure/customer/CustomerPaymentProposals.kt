// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.customer

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.mcp.infrastructure.read.McpDownstreamFault
import com.openbank.mcp.infrastructure.read.McpDownstreamFaultMapper
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * delegation-service `POST /api/v1/payment-proposals` (ADR-0383 D6), the proposal store. Called on
 * mcp-service's OWN service-account (named oidc-client `m2m`, Keycloak client `openbank-mcp`), which
 * is the only identity the store admits to create a proposal and read its minimal hosted status.
 * Approval and execution remain on the native banking channel.
 */
@RegisterRestClient(configKey = "delegation-service")
@RegisterProvider(McpDownstreamFaultMapper::class)
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/payment-proposals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface PaymentProposalStoreClient {
    @POST
    fun create(
        @HeaderParam(IDEMPOTENCY_KEY_HEADER) idempotencyKey: String,
        request: CreatePaymentProposalRequest,
    ): McpProposalReceipt

    @POST
    @Path("/hosted")
    fun createHosted(
        @HeaderParam(IDEMPOTENCY_KEY_HEADER) idempotencyKey: String,
        request: CreateHostedPaymentProposalRequest,
    ): McpProposalReceipt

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
    @Path("/hosted/{id}/status")
    fun getHostedStatus(
        @PathParam("id") proposalId: UUID,
        @QueryParam("partyId") partyId: UUID,
        @QueryParam("mcpClientId") clientId: String,
        @QueryParam("connectionId") connectionId: UUID,
        @QueryParam("keyThumbprint") keyThumbprint: String?,
    ): McpProposalStatus

    companion object {
        const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
    }
}

data class McpProposalStatus(val proposalId: UUID, val status: String, val expiresAt: OffsetDateTime)

@ApplicationScoped
class HostedPaymentProposalStatusReader @Inject constructor(
    @RestClient private val client: PaymentProposalStoreClient,
) {
    fun get(proposalId: UUID, key: GrantKey): McpProposalStatus = client.getHostedStatus(
        proposalId,
        key.partyId,
        key.clientId,
        requireNotNull(key.connectionId),
        key.keyThumbprint,
    )
}

/**
 * Mirrors delegation-service's `CreatePaymentProposalRequest`; kept local (no cross-service import).
 * [amount] is a STRING on the wire: it never passes through a double.
 */
data class CreatePaymentProposalRequest(
    val partyId: UUID,
    val mcpClientId: String,
    val keyThumbprint: String,
    val operationType: String,
    val debtorAccountId: UUID,
    val creditorIban: String?,
    val creditorName: String?,
    val amount: String,
    val currency: String,
    val reference: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val connectionId: UUID? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val destinationAccountId: UUID? = null,
)

data class CreateHostedPaymentProposalRequest(
    val partyId: UUID,
    val mcpClientId: String,
    val connectionId: UUID,
    val operationType: String,
    val debtorAccountId: UUID,
    val creditorIban: String?,
    val creditorName: String?,
    val amount: String,
    val currency: String,
    val reference: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val destinationAccountId: UUID? = null,
)

/** The store's answer to mcp-service: an id, a state and an expiry — never an approval handle. */
data class McpProposalReceipt(
    val proposalId: UUID? = null,
    val status: String? = null,
    val deduplicated: Boolean? = null,
    val expiresAt: String? = null,
    val summary: String? = null,
)

/** The store, as the propose tool sees it. Every failure is a [ProposalStoreRefusal] or a transport error. */
interface PaymentProposalStore {
    fun create(idempotencyKey: String, request: CreatePaymentProposalRequest): McpProposalReceipt
    fun createHosted(idempotencyKey: String, request: CreateHostedPaymentProposalRequest): McpProposalReceipt
}

/** A 4xx from the store, with its machine-readable `code` when it sent one. */
class ProposalStoreRefusal(
    val status: Int,
    val code: String?,
    /** ADR-0400 D3: the store's closed mandate reason, or null when absent or not in the vocabulary. */
    val mandateReason: String? = null,
) : RuntimeException("proposal store refused ($status${code?.let { " $it" } ?: ""})")

@ApplicationScoped
class RestPaymentProposalStore @Inject constructor(
    @RestClient private val client: PaymentProposalStoreClient,
    private val mapper: ObjectMapper,
) : PaymentProposalStore {
    override fun create(idempotencyKey: String, request: CreatePaymentProposalRequest): McpProposalReceipt =
        callStore { client.create(idempotencyKey, request) }

    override fun createHosted(
        idempotencyKey: String,
        request: CreateHostedPaymentProposalRequest,
    ): McpProposalReceipt = callStore { client.createHosted(idempotencyKey, request) }

    private inline fun callStore(call: () -> McpProposalReceipt): McpProposalReceipt = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WebApplicationException) {
        val status = e.response?.status ?: 0
        val body = if (status in CLIENT_ERRORS || status == UNAVAILABLE) bodyOf(e) else null
        val code = codeOf(body)
        // ADR-0400 D2/D3: the store could not evaluate the customer's mandate. A defined outcome with
        // its own fixed sentence, not a transport failure; every other 5xx stays one.
        if (status == UNAVAILABLE && code == MANDATE_CHECK_UNAVAILABLE) throw ProposalStoreRefusal(status, code)
        if (status !in CLIENT_ERRORS) throw e
        throw ProposalStoreRefusal(status, code, mandateReasonOf(body))
    }

    @Suppress("TooGenericExceptionCaught") // an unreadable error body only loses the code, never the refusal
    private fun bodyOf(e: WebApplicationException): JsonNode? = try {
        mapper.readTree(e.response.readEntity(String::class.java))
    } catch (ignored: Exception) {
        null
    }

    private fun codeOf(body: JsonNode?): String? =
        body?.path("code")?.takeIf { it.isTextual }?.asText()?.takeIf { CODE_SHAPE.matches(it) }

    /**
     * The reason is the `code` of the problem violation on field `mandate` (the store renders through
     * the fleet DomainExceptionMapper, ADR-0326). Only a value of the closed ADR-0400 vocabulary
     * survives; anything else is dropped, never relayed.
     */
    private fun mandateReasonOf(body: JsonNode?): String? = body?.path("violations")
        ?.firstOrNull { it.path("field").asText() == "mandate" }
        ?.path("code")?.takeIf { it.isTextual }?.asText()?.takeIf { it in MANDATE_REASONS }

    private companion object {
        val CLIENT_ERRORS = 400..499
        const val UNAVAILABLE = 503
        const val MANDATE_CHECK_UNAVAILABLE = "MANDATE_CHECK_UNAVAILABLE"
        val CODE_SHAPE = Regex("^[A-Z_]{1,64}$")
        val MANDATE_REASONS = setOf(
            "PER_PAYMENT_LIMIT",
            "PERIOD_LIMIT",
            "CURRENCY_NOT_ALLOWED",
            "PAYEE_NOT_ALLOWED",
            "MANDATE_EXPIRED",
            "MANDATE_REQUIRED",
        )
    }
}
