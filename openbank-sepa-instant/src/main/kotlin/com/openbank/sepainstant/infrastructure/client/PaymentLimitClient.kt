// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.client

import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.sepainstant.application.port.out.PaymentLimitAnswer
import com.openbank.sepainstant.application.port.out.PaymentLimitPort
import com.openbank.sepainstant.application.port.out.PaymentLimitSettlement
import com.openbank.sepainstant.domain.model.SctInstPayment
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.quarkus.runtime.Startup
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.util.UUID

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
        request: ReserveLimitRequest,
    ): Uni<LimitReservationResponse>

    @POST
    @Path("/{paymentId}/confirm")
    fun confirm(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @PathParam("paymentId") paymentId: UUID,
    ): Uni<LimitReservationResponse>

    @POST
    @Path("/{paymentId}/release")
    fun release(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @PathParam("paymentId") paymentId: UUID,
    ): Uni<LimitReservationResponse>
}

data class ReserveLimitRequest(val paymentId: UUID, val amount: BigDecimal, val currency: String)

data class LimitReservationResponse(
    val paymentId: UUID? = null,
    val accountId: UUID? = null,
    val state: String? = null,
)

data class LimitErrorResponse(val code: String? = null)

private const val LIMIT_REFUSAL_STATUS = 422
private val REFUSALS = setOf("PAYMENT_LIMIT_PER_PAYMENT", "PAYMENT_LIMIT_PER_DAY", "PAYMENT_LIMIT_CURRENCY")

/** Fail closed on transport errors, unexpected codes and a reply that belongs to another payment. */
@Startup
@ApplicationScoped
class PaymentLimitClient(
    @RestClient private val client: PaymentLimitRestClient,
    @ConfigProperty(name = "openbank.sct-inst.payment-limits.enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.sct-inst.scheme-submission.enabled", defaultValue = "false")
    schemeSubmissionEnabled: Boolean,
) : PaymentLimitPort {
    init {
        require(!enabled || schemeSubmissionEnabled) { "Payment limits require the guarded scheme dispatch path" }
    }

    private val log = Logger.getLogger(PaymentLimitClient::class.java)

    override fun reserve(payment: SctInstPayment): Uni<PaymentLimitAnswer> {
        if (!enabled) return Uni.createFrom().item(PaymentLimitAnswer.BYPASSED)
        val request = ReserveLimitRequest(payment.paymentId, payment.amount.amount, payment.currency)
        return Uni.createFrom().deferred {
            client.reserve(payment.debtorAccountId, payment.paymentId.toString(), request)
        }
            .map { reply ->
                if (reply?.paymentId == payment.paymentId &&
                    reply.accountId == payment.debtorAccountId &&
                    reply.state == "RESERVED"
                ) {
                    PaymentLimitAnswer.RESERVED
                } else {
                    PaymentLimitAnswer.UNAVAILABLE
                }
            }
            .onFailure().recoverWithItem { failure -> decision(failure) }
    }

    private fun decision(failure: Throwable): PaymentLimitAnswer {
        val response = (failure as? WebApplicationException)?.response
        if (response?.status == LIMIT_REFUSAL_STATUS) {
            val code = runCatching { response.readEntity(LimitErrorResponse::class.java)?.code }.getOrNull()
            if (code in REFUSALS) return PaymentLimitAnswer.REFUSED
        }
        log.warnf("Payment limit reservation unavailable (%s)", failure.javaClass.simpleName)
        return PaymentLimitAnswer.UNAVAILABLE
    }

    override fun settle(payment: SctInstPayment, settlement: PaymentLimitSettlement): Uni<Void> {
        if (!enabled) return Uni.createFrom().voidItem()
        return Uni.createFrom().deferred {
            when (settlement) {
                PaymentLimitSettlement.CONFIRM ->
                    client.confirm(payment.debtorAccountId, payment.paymentId.toString(), payment.paymentId)
                PaymentLimitSettlement.RELEASE ->
                    client.release(payment.debtorAccountId, payment.paymentId.toString(), payment.paymentId)
            }
        }.invoke { reply ->
            val expected = when (settlement) {
                PaymentLimitSettlement.CONFIRM -> "CONFIRMED"
                PaymentLimitSettlement.RELEASE -> "RELEASED"
            }
            if (reply?.paymentId != payment.paymentId ||
                reply.accountId != payment.debtorAccountId ||
                reply.state != expected
            ) {
                log.warnf("Unexpected payment limit settlement reply for %s", payment.paymentId)
            }
        }.onFailure().invoke { failure ->
            log.warnf(
                "Limit %s failed for payment %s (%s)",
                settlement,
                payment.paymentId,
                failure.javaClass.simpleName,
            )
        }.onFailure().recoverWithNull().replaceWithVoid()
    }
}
