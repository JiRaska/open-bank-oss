// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.psd2.application.port.`in`.GetPaymentStatusQuery
import com.openbank.psd2.application.port.`in`.InitiatePaymentCommand
import com.openbank.psd2.application.port.`in`.PaymentAuthorisationQuery
import com.openbank.psd2.application.port.`in`.PaymentInitiationUseCase
import com.openbank.psd2.application.usecase.DomesticCzCurrency
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.PaymentInitiation
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.SipoPayment
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * Berlin Group NextGenPSD2 XS2A 1.3.12 — Payment Initiation (PIS) endpoints (ADR-0090 P2).
 *
 * Reuses [PaymentInitiationUseCase]; only path/headers/wire shape are Berlin-conformant
 * ([BerlinXs2aMappers]). This is the **money-path** surface — TPP auth + PISP role are enforced
 * upstream by EidasMtlsFilter (the `/payments` path segment selects the PISP role), and the use
 * case validates a payment-authorising consent before delegating to transaction-service.
 *
 * P2 shipped the pan-EU Berlin SEPA products; P3 layers the Czech **ČOBS** products on the same
 * path — `domestic-cz` (VS/SS/KS symbols) and `sipo` — by deserialising the request body to the
 * product-specific shape. Single-payment `POST` + `GET …/status` per spec; payment-information
 * `GET` and QSEAL signing follow in P4.
 */
@Path("/v1/payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class BerlinPisResource(
    private val pis: PaymentInitiationUseCase,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {
    @POST
    @Path("/{paymentProduct}")
    @Authorize(action = "psd2.initiate", resource = "")
    suspend fun initiate(
        @PathParam("paymentProduct") paymentProduct: String,
        body: JsonNode,
        @HeaderParam("Consent-ID") consentId: String?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val tppId = ctx.getProperty("tppId") as? String ?: return tppMissing()
        val product = BerlinXs2aMappers.productOf(paymentProduct) ?: return productNotSupported()
        if (xRequestId.isNullOrBlank()) return missingRequestId()
        val payment = runCatching {
            val parsed = deserialize(product, body)
            if (product == PaymentProduct.DOMESTIC_CZ) {
                DomesticCzCurrency.normalize(parsed as DomesticCzPayment)
            } else {
                parsed
            }
        }.getOrElse { return malformedBody() }

        val consent = consentId?.ifBlank { null }
        // X-Request-ID is the NextGenPSD2 request identifier and has always been this surface's
        // idempotency key; it is now bound to the fingerprint of the payment that executes (#10916).
        val cacheKey = "psd2:v1:payment:$tppId:${product.name}:$xRequestId"
        val requestHash = RequestFingerprints.of(
            objectMapper,
            "POST",
            "/v1/payments/${BerlinXs2aMappers.productSegment(product)}",
            mapOf("consentId" to consent, "payment" to payment),
        )
        return Psd2Idempotency.execute(
            idempotencyStore,
            cacheKey,
            requestHash,
            replay = { cached -> Response.status(cached.statusCode).header("X-Request-ID", xRequestId) },
            conflict = { code, text ->
                Psd2Idempotency.conflictResponse(code, text).header("X-Request-ID", xRequestId)
            },
        ) {
            val result = pis.initiatePayment(InitiatePaymentCommand(tppId, consent, product, payment, xRequestId))
            val body = BerlinXs2aMappers.paymentInitiated(product, result)
            Psd2Idempotency.Completed(
                Response.status(Response.Status.CREATED)
                    .header("X-Request-ID", xRequestId)
                    .header("ASPSP-SCA-Approach", "DECOUPLED")
                    .header("Location", "/v1/payments/${BerlinXs2aMappers.productSegment(product)}/${result.paymentId}")
                    .entity(body)
                    .build(),
                Response.Status.CREATED.statusCode,
                objectMapper.writeValueAsString(body),
            )
        }
    }

    @GET
    @Path("/{paymentProduct}/{paymentId}/status")
    @Authorize(action = "psd2.read", resource = "#paymentId")
    suspend fun getStatus(
        @PathParam("paymentProduct") paymentProduct: String,
        @PathParam("paymentId") paymentId: String,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val tppId = ctx.getProperty("tppId") as? String ?: return tppMissing()
        val product = BerlinXs2aMappers.productOf(paymentProduct) ?: return productNotSupported()
        val status = pis.getPaymentStatus(GetPaymentStatusQuery(paymentId, tppId, product))
        return echo(xRequestId).entity(BerlinXs2aMappers.paymentStatus(status)).build()
    }

    @GET
    @Path("/{paymentProduct}/{paymentId}/authorisations/{authorisationId}")
    @Authorize(action = "psd2.read", resource = "#paymentId")
    suspend fun getAuthorisation(
        @PathParam("paymentProduct") paymentProduct: String,
        @PathParam("paymentId") paymentId: String,
        @PathParam("authorisationId") authorisationId: String,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val tppId = ctx.getProperty("tppId") as? String ?: return tppMissing()
        val product = BerlinXs2aMappers.productOf(paymentProduct) ?: return productNotSupported()
        val status = pis.getAuthorisation(PaymentAuthorisationQuery(paymentId, authorisationId, tppId, product))
        return echo(xRequestId).entity(mapOf("scaStatus" to status.wire)).build()
    }

    /** Bind the JSON body to the product-specific shape — ČOBS products carry VS/SS/KS / SIPO fields. */
    private fun deserialize(product: PaymentProduct, body: JsonNode): Any = when (product) {
        PaymentProduct.SEPA_CREDIT_TRANSFERS,
        PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS,
        -> objectMapper.treeToValue(body, PaymentInitiation::class.java)
        PaymentProduct.DOMESTIC_CZ -> objectMapper.treeToValue(body, DomesticCzPayment::class.java)
        PaymentProduct.SIPO -> objectMapper.treeToValue(body, SipoPayment::class.java)
    }

    private fun echo(xRequestId: String?): Response.ResponseBuilder =
        Response.ok().apply { xRequestId?.let { header("X-Request-ID", it) } }

    private fun tppMissing() = Response.status(Response.Status.UNAUTHORIZED)
        .entity(BerlinXs2aMappers.tppError("CERTIFICATE_MISSING")).build()

    private fun missingRequestId() = Response.status(Response.Status.BAD_REQUEST)
        .entity(BerlinXs2aMappers.tppError("FORMAT_ERROR", "X-Request-ID header is mandatory")).build()

    private fun productNotSupported() = Response.status(Response.Status.NOT_FOUND)
        .entity(BerlinXs2aMappers.tppError("PRODUCT_UNKNOWN", "Unknown payment product")).build()

    private fun malformedBody() = Response.status(Response.Status.BAD_REQUEST)
        .entity(BerlinXs2aMappers.tppError("FORMAT_ERROR", "Request body does not match the payment product")).build()
}
