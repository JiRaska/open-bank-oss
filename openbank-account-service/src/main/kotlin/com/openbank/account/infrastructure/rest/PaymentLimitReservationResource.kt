// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.port.`in`.PaymentLimitReservationKey
import com.openbank.account.application.port.`in`.PaymentLimitUseCase
import com.openbank.account.application.port.`in`.ReservePaymentLimitCommand
import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.money.Money
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Payment rails reserve an account's payment limit before they submit, then confirm or release it
 * (ADR-0374 D5). The policy admits only the rails' own machine identities.
 */
@Path("/api/v1/accounts/{accountId}/payment-limit-reservations")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(Roles.API)
class PaymentLimitReservationResource(
    private val paymentLimits: PaymentLimitUseCase,
    private val identity: SecurityIdentity,
) {

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authorize(action = "account.paymentLimit.reserve", resource = "#accountId")
    @Operation(summary = "Reserve a payment's amount against the account's limits")
    suspend fun reserve(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        request: ReservePaymentLimitRequest?,
    ): Response {
        val rail = verifiedRail()
        requireNotNull(request) { "request body is required" }
        val paymentId = requireNotNull(request.paymentId) { "paymentId is required" }
        requirePaymentKey(paymentId, idempotencyKey)
        val amount = requireNotNull(request.amount) { "amount is required" }
        val currency = requireNotNull(request.currency) { "currency is required" }
        require(amount.signum() > 0) { "amount must be positive" }
        val result = paymentLimits.reserve(
            ReservePaymentLimitCommand(
                accountId,
                paymentId,
                Money.of(amount, currency),
                rail = rail,
            ),
        )
        return Response.status(Response.Status.CREATED)
            .entity(PaymentLimitReservationResponse.from(result.reservation))
            .header("X-Idempotency-Replayed", result.replayed.toString())
            .build()
    }

    @POST
    @Path("/{paymentId}/confirm")
    @Authorize(action = "account.paymentLimit.finalize", resource = "#accountId")
    @Operation(summary = "The payment was accepted: its amount stays used")
    suspend fun confirm(
        @PathParam("accountId") accountId: UUID,
        @PathParam("paymentId") paymentId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): PaymentLimitReservationResponse =
        PaymentLimitReservationResponse.from(paymentLimits.confirm(key(accountId, paymentId, idempotencyKey)))

    @POST
    @Path("/{paymentId}/release")
    @Authorize(action = "account.paymentLimit.finalize", resource = "#accountId")
    @Operation(summary = "The payment did not happen: its amount is given back")
    suspend fun release(
        @PathParam("accountId") accountId: UUID,
        @PathParam("paymentId") paymentId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): PaymentLimitReservationResponse =
        PaymentLimitReservationResponse.from(paymentLimits.release(key(accountId, paymentId, idempotencyKey)))

    private fun key(accountId: UUID, paymentId: UUID, idempotencyKey: String?): PaymentLimitReservationKey {
        val rail = verifiedRail()
        requirePaymentKey(paymentId, idempotencyKey)
        return PaymentLimitReservationKey(accountId, paymentId, rail = rail)
    }

    // Keep ownership bound to the verified client even when policy decisions are advisory.
    private fun verifiedRail(): String = ServiceAccountIdentity.verifiedPrincipalName(identity)
        ?.takeIf { it in PAYMENT_RAILS }
        ?: throw ForbiddenException("caller is not a payment rail")

    private companion object {
        val PAYMENT_RAILS = setOf(
            "service-account-openbank-domestic-payment",
            "service-account-openbank-sepa-payment",
            "service-account-openbank-sepa-instant",
        )
    }

    private fun requirePaymentKey(paymentId: UUID, idempotencyKey: String?) {
        require(idempotencyKey == paymentId.toString()) { "Idempotency-Key must equal the paymentId" }
    }
}

data class ReservePaymentLimitRequest(val paymentId: UUID?, val amount: BigDecimal?, val currency: String?)

data class PaymentLimitReservationResponse(
    val paymentId: UUID,
    val accountId: UUID,
    val amount: BigDecimal,
    val currency: String,
    val state: String,
    val reservedAt: Instant,
    val settledAt: Instant?,
) {
    companion object {
        fun from(reservation: PaymentLimitReservation) = PaymentLimitReservationResponse(
            paymentId = reservation.paymentId,
            accountId = reservation.accountId,
            amount = reservation.amount.amount,
            currency = reservation.amount.currency.code,
            state = reservation.state.name,
            reservedAt = reservation.reservedAt,
            settledAt = reservation.settledAt,
        )
    }
}
