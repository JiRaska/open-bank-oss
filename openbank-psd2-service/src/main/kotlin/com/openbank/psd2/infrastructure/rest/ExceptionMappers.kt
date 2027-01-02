// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.application.usecase.AccessExceededException
import com.openbank.psd2.application.usecase.ApprovalRequestsExceededException
import com.openbank.psd2.application.usecase.AuthorisationNotFoundException
import com.openbank.psd2.application.usecase.ConsentExpiredException
import com.openbank.psd2.application.usecase.ConsentNotFoundException
import com.openbank.psd2.application.usecase.ConsentNotPendingException
import com.openbank.psd2.application.usecase.ConsentUnauthorizedException
import com.openbank.psd2.application.usecase.FundsConfirmationUnavailableException
import com.openbank.psd2.application.usecase.InvalidPaymentProductException
import com.openbank.psd2.application.usecase.PaymentInitiationUnavailableException
import com.openbank.psd2.application.usecase.PaymentNotFoundException
import com.openbank.psd2.application.usecase.PaymentRequestReusedException
import com.openbank.psd2.application.usecase.Psd2RequestFormatException
import com.openbank.psd2.application.usecase.TppNotAuthorizedException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import org.jboss.logging.Logger

private fun tppMsg(category: String, code: String, text: String) =
    mapOf("tppMessages" to listOf(mapOf("category" to category, "code" to code, "text" to text)))

@Provider
class ConsentNotFoundMapper : ExceptionMapper<ConsentNotFoundException> {
    override fun toResponse(e: ConsentNotFoundException): Response =
        Response.status(404).entity(tppMsg("ERROR", "CONSENT_UNKNOWN", e.message ?: "Consent not found")).build()
}

@Provider
class PaymentNotFoundMapper : ExceptionMapper<PaymentNotFoundException> {
    override fun toResponse(e: PaymentNotFoundException): Response = Response.status(Response.Status.NOT_FOUND)
        .entity(tppMsg("ERROR", "RESOURCE_UNKNOWN", e.message ?: "Unknown")).build()
}

@Provider
class PaymentInitiationUnavailableMapper : ExceptionMapper<PaymentInitiationUnavailableException> {
    override fun toResponse(e: PaymentInitiationUnavailableException): Response =
        Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .entity(tppMsg("ERROR", "SERVICE_UNAVAILABLE", e.message ?: "Unavailable")).build()
}

@Provider
class FundsConfirmationUnavailableMapper : ExceptionMapper<FundsConfirmationUnavailableException> {
    override fun toResponse(e: FundsConfirmationUnavailableException): Response =
        Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .entity(tppMsg("ERROR", "SERVICE_UNAVAILABLE", e.message ?: "Unavailable")).build()
}

@Provider
class PaymentRequestReusedMapper : ExceptionMapper<PaymentRequestReusedException> {
    override fun toResponse(e: PaymentRequestReusedException): Response =
        Psd2Idempotency.conflictResponse(Psd2Idempotency.KEY_REUSED, e.message ?: "Conflict").build()
}

@Provider
class AuthorisationNotFoundMapper : ExceptionMapper<AuthorisationNotFoundException> {
    override fun toResponse(e: AuthorisationNotFoundException): Response = Response.status(Response.Status.NOT_FOUND)
        .entity(tppMsg("ERROR", "RESOURCE_UNKNOWN", e.message ?: "Unknown")).build()
}

@Provider
class ConsentNotPendingMapper : ExceptionMapper<ConsentNotPendingException> {
    override fun toResponse(e: ConsentNotPendingException): Response = Response.status(Response.Status.CONFLICT)
        .entity(tppMsg("ERROR", "STATUS_INVALID", e.message ?: "Conflict")).build()
}

@Provider
class ConsentUnauthorizedMapper : ExceptionMapper<ConsentUnauthorizedException> {
    override fun toResponse(e: ConsentUnauthorizedException): Response =
        Response.status(401).entity(tppMsg("ERROR", "CONSENT_INVALID", e.message ?: "Unauthorized")).build()
}

@Provider
class ConsentExpiredMapper : ExceptionMapper<ConsentExpiredException> {
    override fun toResponse(e: ConsentExpiredException): Response = Response.status(Response.Status.UNAUTHORIZED)
        .entity(tppMsg("ERROR", "CONSENT_EXPIRED", e.message ?: "Consent expired")).build()
}

@Provider
class AccessExceededMapper : ExceptionMapper<AccessExceededException> {
    override fun toResponse(e: AccessExceededException): Response = Response.status(Response.Status.TOO_MANY_REQUESTS)
        .entity(tppMsg("ERROR", "ACCESS_EXCEEDED", e.message ?: "Access exceeded")).build()
}

@Provider
class ApprovalRequestsExceededMapper : ExceptionMapper<ApprovalRequestsExceededException> {
    override fun toResponse(e: ApprovalRequestsExceededException): Response =
        Response.status(Response.Status.TOO_MANY_REQUESTS)
            .entity(tppMsg("ERROR", "ACCESS_EXCEEDED", e.message ?: "Too many requests")).build()
}

/** Fail closed and say so: the TPP may retry, and must not read an outage as an answer about the PSU. */
@Provider
class UpstreamUnavailableMapper : ExceptionMapper<UpstreamUnavailableException> {
    private val log = Logger.getLogger(UpstreamUnavailableMapper::class.java)

    override fun toResponse(e: UpstreamUnavailableException): Response {
        log.warnf(e.cause, "XS2A request refused: %s", e.message)
        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .entity(tppMsg("ERROR", "SERVICE_UNAVAILABLE", "The service is temporarily unavailable"))
            .build()
    }
}

@Provider
class TppNotAuthorizedMapper : ExceptionMapper<TppNotAuthorizedException> {
    override fun toResponse(e: TppNotAuthorizedException): Response =
        Response.status(401).entity(tppMsg("ERROR", "CERTIFICATE_INVALID", e.message ?: "TPP not authorized")).build()
}

@Provider
class InvalidPaymentProductMapper : ExceptionMapper<InvalidPaymentProductException> {
    override fun toResponse(e: InvalidPaymentProductException): Response =
        Response.status(400).entity(tppMsg("ERROR", "PRODUCT_INVALID", e.message ?: "Invalid payment product")).build()
}

// Replaces ExceptionMapper<IllegalArgumentException> (issue #526): a service-local mapper for a
// JDK type openbank-libs-runtime already maps to a DIFFERENT response shape (its generic
// ApiError, not this service's Berlin Group tppMessages envelope) collides non-deterministically
// — both happen to answer 400, but which body shape a TPP client got was a per-request lottery.
@Provider
class Psd2RequestFormatMapper : ExceptionMapper<Psd2RequestFormatException> {
    override fun toResponse(e: Psd2RequestFormatException): Response = Response.status(Response.Status.BAD_REQUEST)
        .entity(tppMsg("ERROR", "FORMAT_ERROR", e.message ?: "Bad request"))
        .build()
}
