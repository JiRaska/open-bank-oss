// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.client

import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitPort
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * account-service's limit reservations. It admits this service by its own identity only, so the bearer
 * comes from the named oidc-client `m2m`, not from the shared one the account reads use.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/accounts/{accountId}/payment-limit-reservations")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
interface PaymentLimitRestClient {
    @POST
    fun reserve(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        request: PaymentLimitReservationRequestDto,
    ): Uni<PaymentLimitReservationDto>

    @POST
    @Path("/{paymentId}/confirm")
    fun confirm(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @PathParam("paymentId") paymentId: UUID,
    ): Uni<PaymentLimitReservationDto>

    @POST
    @Path("/{paymentId}/release")
    fun release(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @PathParam("paymentId") paymentId: UUID,
    ): Uni<PaymentLimitReservationDto>
}

data class PaymentLimitReservationRequestDto(val paymentId: UUID, val amount: BigDecimal, val currency: String)

data class PaymentLimitReservationDto(
    val paymentId: UUID? = null,
    val accountId: UUID? = null,
    val state: String? = null,
) {
    fun matches(payment: DomesticPayment, expected: String): Boolean =
        paymentId == payment.id && accountId == payment.debtorAccountId && state == expected
}

private const val HTTP_UNPROCESSABLE = 422
private const val HTTP_NOT_FOUND = 404
private val OVER_LIMIT_CODES = setOf("PAYMENT_LIMIT_PER_PAYMENT", "PAYMENT_LIMIT_PER_DAY")
private const val OTHER_CURRENCY_CODE = "PAYMENT_LIMIT_CURRENCY"
private const val NO_RESERVATION_CODE = "PAYMENT_LIMIT_RESERVATION_NOT_FOUND"

/** Only a status together with its own code is a decision; every other failure is no answer. */
@ApplicationScoped
class PaymentLimitClient(@RestClient private val client: PaymentLimitRestClient) : PaymentLimitPort {

    private val log = Logger.getLogger(PaymentLimitClient::class.java)

    @Suppress("TooGenericExceptionCaught")
    override suspend fun reserve(payment: DomesticPayment): PaymentLimitAnswer = try {
        val request = PaymentLimitReservationRequestDto(payment.id, payment.amount.amount, payment.currency)
        val held = client.reserve(payment.debtorAccountId, payment.id.toString(), request)
            .awaitSuspending()
        // A confirmed reservation belongs to an earlier submission and cannot permit a fresh dispatch.
        if (held?.matches(payment, "RESERVED") == true) {
            PaymentLimitAnswer.RESERVED
        } else {
            PaymentLimitAnswer.UNAVAILABLE
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: WebApplicationException) {
        val code = ex.response.errorCode()
        log.infof("Payment limit reservation answered HTTP %d (%s)", ex.response.status, code)
        when {
            ex.response.status != HTTP_UNPROCESSABLE -> PaymentLimitAnswer.UNAVAILABLE
            code in OVER_LIMIT_CODES -> PaymentLimitAnswer.OVER_LIMIT
            code == OTHER_CURRENCY_CODE -> PaymentLimitAnswer.OTHER_CURRENCY
            else -> PaymentLimitAnswer.UNAVAILABLE
        }
    } catch (ex: Exception) {
        log.warnf("Payment limit reservation failed (%s)", ex.javaClass.simpleName)
        PaymentLimitAnswer.UNAVAILABLE
    }

    override suspend fun confirm(payment: DomesticPayment): PaymentLimitSettlement =
        settle(payment, "CONFIRMED") { client.confirm(payment.debtorAccountId, payment.id.toString(), payment.id) }

    override suspend fun release(payment: DomesticPayment): PaymentLimitSettlement =
        settle(payment, "RELEASED") { client.release(payment.debtorAccountId, payment.id.toString(), payment.id) }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun settle(
        payment: DomesticPayment,
        expected: String,
        call: () -> Uni<PaymentLimitReservationDto>,
    ): PaymentLimitSettlement = try {
        val reply = call().awaitSuspending()
        if (reply?.matches(payment, expected) == true) {
            PaymentLimitSettlement.DONE
        } else {
            log.warn("Unexpected payment limit settlement reply")
            PaymentLimitSettlement.FAILED
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: WebApplicationException) {
        val code = ex.response.errorCode()
        if (ex.response.status == HTTP_NOT_FOUND && code == NO_RESERVATION_CODE) {
            PaymentLimitSettlement.NONE
        } else {
            log.warnf("Payment limit settlement answered HTTP %d (%s)", ex.response.status, code)
            PaymentLimitSettlement.FAILED
        }
    } catch (ex: Exception) {
        log.warnf("Payment limit settlement failed (%s)", ex.javaClass.simpleName)
        PaymentLimitSettlement.FAILED
    }

    private fun Response.errorCode(): String? =
        runCatching { readEntity(AccountErrorDto::class.java)?.code }.getOrNull()
}
