// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.PaymentRails
import com.openbank.psd2.application.port.out.RailAnswer
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.util.UUID

/**
 * The payment services, called as Keycloak client `openbank-psd2`. Each lets it create payments only under
 * keys `psd2-payment:<uuid>` and read back only those.
 */
@RegisterRestClient(configKey = "domestic-payment")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/domestic-payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface DomesticPaymentRestClient {
    @POST
    fun create(@HeaderParam("Idempotency-Key") key: String, order: DomesticOrder): Uni<RailPayment>

    @GET
    @Path("/{paymentId}")
    fun get(@PathParam("paymentId") paymentId: UUID): Uni<RailPayment>

    @GET
    @Path("/third-party/{initiationId}")
    fun find(@PathParam("initiationId") initiationId: UUID): Uni<RailLookup>
}

@RegisterRestClient(configKey = "sepa-payment")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/sepa-payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface SepaPaymentRestClient {
    @POST
    fun create(@HeaderParam("Idempotency-Key") key: String, order: SepaOrder): Uni<RailPayment>

    @GET
    @Path("/{paymentId}")
    fun get(@PathParam("paymentId") paymentId: UUID): Uni<RailPayment>

    @GET
    @Path("/third-party/{initiationId}")
    fun find(@PathParam("initiationId") initiationId: UUID): Uni<RailLookup>
}

@RegisterRestClient(configKey = "sepa-instant")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/sepa-instant")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface SepaInstantRestClient {
    @POST
    fun create(@HeaderParam("Idempotency-Key") key: String, order: InstantOrder): Uni<InstantRailPayment>

    @GET
    @Path("/{paymentId}")
    fun get(@PathParam("paymentId") paymentId: UUID): Uni<InstantRailPayment>

    @GET
    @Path("/third-party/{initiationId}")
    fun find(@PathParam("initiationId") initiationId: UUID): Uni<RailLookup>
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class DomesticOrder(
    val debtorAccountId: UUID,
    val debtorAccountNumber: String,
    val debtorBankCode: String,
    val debtorName: String,
    val creditorAccountNumber: String,
    val creditorBankCode: String,
    val creditorName: String,
    val amount: BigDecimal,
    val currency: String,
    val variableSymbol: String?,
    val specificSymbol: String?,
    val constantSymbol: String?,
    val messageForPayee: String?,
    val priority: String,
    val endToEndId: String,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class SepaOrder(
    val type: String,
    val debtorAccountId: UUID,
    val debtorIban: String,
    val debtorName: String,
    val creditorIban: String,
    val creditorName: String,
    val amount: BigDecimal,
    val currency: String,
    val remittanceInfo: String?,
    val endToEndId: String,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class InstantOrder(
    val idempotencyKey: String,
    val debtorAccountId: UUID,
    val debtorIban: String,
    val debtorName: String,
    val creditorIban: String,
    val creditorName: String,
    val amount: BigDecimal,
    val currency: String,
    val remittanceInfo: String?,
    val endToEndId: String,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class RailPayment(val id: UUID? = null, val status: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class InstantRailPayment(val paymentId: UUID? = null, val status: String? = null)

/** `FOUND` with the payment's id, or `UNKNOWN`. Anything else, a 404 included, is not an answer. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class RailLookup(val outcome: String? = null, val paymentId: UUID? = null)

private const val SUBMIT_TIMEOUT_MS = 10_000L
private const val READ_TIMEOUT_MS = 3_000L

/** Not retried here: the caller repeats the same key later, once it holds the payment again. */
@ApplicationScoped
class PaymentRailGateway(
    @RestClient private val domestic: DomesticPaymentRestClient,
    @RestClient private val sepa: SepaPaymentRestClient,
    @RestClient private val instant: SepaInstantRestClient,
) {
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "The caller owns resubmission with the same payment key")
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(SUBMIT_TIMEOUT_MS)
    suspend fun submit(initiation: Initiation): RailAnswer = try {
        val key = "psd2-payment:${initiation.id}"
        val id = when (initiation.product) {
            PaymentProduct.DOMESTIC_CZ -> domestic.create(key, domesticOrder(initiation)).awaitSuspending().id
            PaymentProduct.SEPA_CREDIT_TRANSFERS -> sepa.create(key, sepaOrder(initiation)).awaitSuspending().id
            PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS ->
                instant.create(key, instantOrder(key, initiation)).awaitSuspending().paymentId
            PaymentProduct.SIPO -> error("SIPO has no payment rail")
        }
        RailAnswer.Accepted(requireNotNull(id) { "payment without an id" })
    } catch (e: WebApplicationException) {
        // Only these two say that the order was read and turned down. 401, 403, 409 and 5xx do not.
        if (e.response.status !in REFUSALS) {
            if (e.response.status in NEEDS_OPERATOR) {
                log.errorf(
                    "Payment service answered %d to payment %s; it needs an operator if this repeats",
                    e.response.status,
                    initiation.id,
                )
            }
            throw e
        }
        RailAnswer.Refused
    }

    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Read rail status once per poll")
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(READ_TIMEOUT_MS)
    suspend fun status(product: PaymentProduct, id: UUID): String = requireNotNull(
        when (product) {
            PaymentProduct.DOMESTIC_CZ -> domestic.get(id).awaitSuspending().status
            PaymentProduct.SEPA_CREDIT_TRANSFERS -> sepa.get(id).awaitSuspending().status
            PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS -> instant.get(id).awaitSuspending().status
            PaymentProduct.SIPO -> error("SIPO has no payment rail")
        },
    ) { "payment without a status" }

    /** The payment an earlier attempt created, or null when the payment service holds none. */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Reconcile by initiation ID in a single lookup")
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(READ_TIMEOUT_MS)
    suspend fun find(initiation: Initiation): UUID? {
        val lookup = when (initiation.product) {
            PaymentProduct.DOMESTIC_CZ -> domestic.find(initiation.id)
            PaymentProduct.SEPA_CREDIT_TRANSFERS -> sepa.find(initiation.id)
            PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS -> instant.find(initiation.id)
            PaymentProduct.SIPO -> error("SIPO has no payment rail")
        }.awaitSuspending()
        return when (lookup.outcome) {
            "FOUND" -> requireNotNull(lookup.paymentId) { "found payment without an id" }
            "UNKNOWN" -> null
            else -> error("unreadable payment lookup")
        }
    }

    private fun domesticOrder(initiation: Initiation) = with(initiation.instruction) {
        val debtor = czechAccount(debtorIban)
        val creditor = czechAccount(creditorIban)
        DomesticOrder(
            debtorAccountId = initiation.payer.accountId,
            debtorAccountNumber = debtor.number,
            debtorBankCode = debtor.bankCode,
            debtorName = initiation.payer.name,
            creditorAccountNumber = creditor.number,
            creditorBankCode = creditor.bankCode,
            creditorName = creditorName,
            amount = amount,
            currency = currency,
            variableSymbol = variableSymbol,
            specificSymbol = specificSymbol,
            constantSymbol = constantSymbol,
            messageForPayee = remittance,
            priority = "STANDARD",
            endToEndId = endToEndIdOf(initiation),
        )
    }

    private fun sepaOrder(initiation: Initiation) = with(initiation.instruction) {
        SepaOrder(
            type = "SCT",
            debtorAccountId = initiation.payer.accountId,
            debtorIban = debtorIban,
            debtorName = initiation.payer.name,
            creditorIban = creditorIban,
            creditorName = creditorName,
            amount = amount,
            currency = currency,
            remittanceInfo = remittance,
            endToEndId = endToEndIdOf(initiation),
        )
    }

    private fun instantOrder(key: String, initiation: Initiation) = with(initiation.instruction) {
        InstantOrder(
            idempotencyKey = key,
            debtorAccountId = initiation.payer.accountId,
            debtorIban = debtorIban,
            debtorName = initiation.payer.name,
            creditorIban = creditorIban,
            creditorName = creditorName,
            amount = amount,
            currency = currency,
            remittanceInfo = remittance,
            endToEndId = endToEndIdOf(initiation),
        )
    }

    /** Always the same one for the same payment, or a repeated key would carry a different order. */
    private fun endToEndIdOf(initiation: Initiation) =
        initiation.instruction.endToEndId ?: initiation.id.toString().replace("-", "")

    private class CzechAccount(val number: String, val bankCode: String)

    /** CZkk bbbb pppppp nnnnnnnnnn: bank code, prefix and number, the latter two without leading zeros. */
    private fun czechAccount(iban: String): CzechAccount {
        val prefix = iban.substring(PREFIX_AT, NUMBER_AT).trimStart('0')
        val number = iban.substring(NUMBER_AT).trimStart('0')
        return CzechAccount(if (prefix.isEmpty()) number else "$prefix-$number", iban.substring(BANK_AT, PREFIX_AT))
    }

    private companion object {
        val log: Logger = Logger.getLogger(PaymentRailGateway::class.java)
        val REFUSALS = setOf(400, 422)

        /** Repeating the call does not cure these: access is missing, or the key carries another order. */
        val NEEDS_OPERATOR = setOf(401, 403, 409)
        const val BANK_AT = 4
        const val PREFIX_AT = 8
        const val NUMBER_AT = 14
    }
}

@ApplicationScoped
class RestPaymentRails(private val gateway: PaymentRailGateway) : PaymentRails {

    override suspend fun submit(initiation: Initiation): RailAnswer = authoritative(UPSTREAM) {
        gateway.submit(initiation)
    }

    override suspend fun find(initiation: Initiation): UUID? = authoritative(UPSTREAM) { gateway.find(initiation) }

    /**
     * ACSC only for a payment that its service reports as settled. A state this facade does not know is no
     * answer at all.
     */
    override suspend fun status(product: PaymentProduct, railPaymentId: UUID): PaymentStatus {
        val status = authoritative(UPSTREAM) { gateway.status(product, railPaymentId) }
        return STATUSES[status] ?: throw UpstreamUnavailableException(UPSTREAM)
    }

    private companion object {
        const val UPSTREAM = "payment rail"

        val STATUSES = mapOf(
            "RECEIVED" to PaymentStatus.PDNG,
            "PENDING" to PaymentStatus.PDNG,
            "VALIDATED" to PaymentStatus.ACTC,
            "SENT_TO_CLEARING" to PaymentStatus.PDNG,
            "PROCESSING" to PaymentStatus.PDNG,
            // The scheme did not answer in time, so the payment may still settle.
            "TIMEOUT" to PaymentStatus.PDNG,
            "SETTLED" to PaymentStatus.ACSC,
            "COMPLETED" to PaymentStatus.ACSC,
            "REJECTED" to PaymentStatus.RJCT,
            // The money left and came back, so the payee does not have it.
            "RETURNED" to PaymentStatus.RJCT,
            "RECALLED" to PaymentStatus.RJCT,
            "CANCELLED" to PaymentStatus.CANC,
        )
    }
}
