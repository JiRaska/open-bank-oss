// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.VerifiedTenant
import com.openbank.libs.domain.money.Money
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.sepainstant.application.port.`in`.GetSctInstPaymentUseCase
import com.openbank.sepainstant.application.port.`in`.RecallSctInstPaymentUseCase
import com.openbank.sepainstant.application.port.`in`.SubmitSctInstCommand
import com.openbank.sepainstant.application.port.`in`.SubmitSctInstPaymentUseCase
import com.openbank.sepainstant.domain.error.SctInstSchemeRules
import com.openbank.sepainstant.infrastructure.rest.dto.RecallRequest
import com.openbank.sepainstant.infrastructure.rest.dto.SctInstPaymentResponse
import com.openbank.sepainstant.infrastructure.rest.dto.SubmitSctInstRequest
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

@Path("/api/v1/sepa-instant")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "SCT Inst", description = "SEPA Instant Credit Transfer — sub-10s settlement")
class SctInstResource @Inject constructor(
    private val submitUseCase: SubmitSctInstPaymentUseCase,
    private val getUseCase: GetSctInstPaymentUseCase,
    private val recallUseCase: RecallSctInstPaymentUseCase,
    private val taintContext: SyntheticTaintContext,
) {
    @Inject
    lateinit var identity: SecurityIdentity

    @GET
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "sctInstPayment.list")
    @Operation(summary = "List SCT Inst payments")
    fun listAll(): Uni<Response> = getUseCase.listAll().map { list ->
        Response.ok(list.map(::toResponse)).build()
    }

    // ROLE_API is admitted for psd2-service only, under its own key namespace (#15016).
    @POST
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "sctInstPayment.create")
    @Operation(summary = "Submit SCT Inst payment")
    fun submit(@HeaderParam("Idempotency-Key") idempotencyKey: String?, body: SubmitSctInstRequest?): Uni<Response> {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(body) { "request body is required" }
        ThirdPartyInitiator.requireStaffRoleOrCaller(identity, WRITE_ROLES)
        val key = idempotencyKey ?: body.idempotencyKey
        ThirdPartyInitiator.requireOwnKey(identity, key)
        // #11604: Money is built here, BEFORE the use case looks the idempotency key up — an amount
        // or currency it cannot hold is a 400 (kernel InvalidMoneyException: AMOUNT_SCALE_EXCEEDED /
        // CURRENCY_UNSUPPORTED / VALIDATION_ERROR) that leaves no row, event, screening call or
        // downstream call behind.
        val amount = Money.parseInbound(body.amount, body.currency)
        // #11913: SCT Inst is a euro-only scheme. A valid ISO currency other than EUR is refused here,
        // still before the key is looked up — 400 CURRENCY_NOT_ALLOWED, nothing persisted or screened.
        SctInstSchemeRules.requireSchemeCurrency(amount)
        val cmd = SubmitSctInstCommand(
            idempotencyKey = key,
            debtorAccountId = body.debtorAccountId,
            debtorIban = body.debtorIban,
            debtorName = body.debtorName,
            creditorIban = body.creditorIban,
            creditorName = body.creditorName,
            creditorBic = body.creditorBic,
            amount = amount,
            remittanceInfo = body.remittanceInfo,
            endToEndId = body.endToEndId,
            synthetic = taintContext.tainted,
            originatingTenant = VerifiedTenant.from(identity),
        )
        return submitUseCase.submit(cmd).map { p ->
            Response.status(Response.Status.CREATED).entity(toResponse(p)).build()
        }
    }

    // #10486 batch 7: ROLE_API admits agent-service's OWN machine principal (the sepa_instant_get tool)
    // once the shared openbank-services client loses ROLE_OPERATOR, matching the two list endpoints.
    // OPA (enforced here) grants sctInstPayment.read to service-account-openbank-agent by identity and
    // denies every other ROLE_API holder (sepa_instant_rest_ext.rego: service-agent-sct-inst-read).
    @GET
    @Path("/{paymentId}")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "sctInstPayment.read", resource = "#paymentId")
    @Operation(summary = "Get SCT Inst payment by ID")
    fun getById(@PathParam("paymentId") paymentId: UUID): Uni<Response> {
        val thirdParty = ThirdPartyInitiator.isCaller(identity)
        return getUseCase.getById(paymentId).map { payment ->
            // The same answer as for an absent one, so another customer's payment is not even confirmed to exist.
            if (thirdParty && !ThirdPartyInitiator.owns(payment.idempotencyKey)) {
                throw NotFoundException("Payment $paymentId not found")
            }
            Response.ok(toResponse(payment)).build()
        }
    }

    @GET
    @Path("/debtor/{debtorAccountId}")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS", "ROLE_API")
    @Authorize(action = "sctInstPayment.list", resource = "#debtorAccountId")
    @Operation(summary = "List payments by debtor account")
    fun listByDebtor(
        @PathParam("debtorAccountId") debtorAccountId: UUID,
        @QueryParam("page") @DefaultValue("0") page: Int,
        @QueryParam("size") @DefaultValue("20") size: Int,
    ): Uni<Response> = getUseCase.listByDebtor(debtorAccountId, page, size).map { list ->
        Response.ok(list.map(::toResponse)).build()
    }

    @POST
    @Path("/{paymentId}/recall")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "sctInstPayment.recall", resource = "#paymentId")
    @Operation(summary = "Recall a settled SCT Inst payment")
    fun recall(@PathParam("paymentId") paymentId: UUID, body: RecallRequest?): Uni<Response> {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(body) { "request body is required" }
        return recallUseCase.recall(paymentId, body.reason).map { Response.ok(toResponse(it)).build() }
    }

    private fun toResponse(p: com.openbank.sepainstant.domain.model.SctInstPayment) = SctInstPaymentResponse(
        paymentId = p.paymentId, status = p.status.name,
        debtorIban = p.debtorIban, creditorIban = p.creditorIban,
        amount = p.amount.amount, currency = p.currency, endToEndId = p.endToEndId,
        executionTimeoutAt = p.executionTimeoutAt, settledAt = p.settledAt, createdAt = p.createdAt,
        schemeDispatchedAt = p.schemeDispatchedAt,
    )

    private companion object {
        val WRITE_ROLES = listOf("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    }
}
