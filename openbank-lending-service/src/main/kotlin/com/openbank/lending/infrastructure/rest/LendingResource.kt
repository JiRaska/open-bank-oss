// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.`in`.ApplyForLoanUseCase
import com.openbank.lending.application.port.`in`.CollateralUseCase
import com.openbank.lending.application.port.`in`.DisburseLoanUseCase
import com.openbank.lending.application.port.`in`.ProvisioningUseCase
import com.openbank.lending.application.port.`in`.RepayLoanUseCase
import com.openbank.lending.application.port.`in`.RescheduleLoanUseCase
import com.openbank.lending.application.port.`in`.ServicingUseCase
import com.openbank.lending.application.port.`in`.WriteOffLoanUseCase
import com.openbank.lending.application.usecase.OriginationRefusedException
import com.openbank.lending.application.usecase.LoanRepaymentIncompleteException
import com.openbank.lending.application.usecase.LoanRepaymentRefusedException
import com.openbank.lending.domain.model.ApplicationStateSummary
import com.openbank.lending.domain.model.CollateralDecisionRequest
import com.openbank.lending.domain.model.CollateralRequest
import com.openbank.lending.domain.model.DecisionRequest
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanApplicationRequest
import com.openbank.lending.domain.model.LoanStateSummary
import com.openbank.lending.domain.model.RescheduleRequest
import com.openbank.lending.domain.model.SignApplicationRequest
import com.openbank.lending.domain.model.SubmitDocumentsRequest
import com.openbank.lending.domain.model.WithdrawApplicationRequest
import com.openbank.lending.domain.model.WriteOffRequest
import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.identifiers.CollateralId
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Lending REST surface (ADR-0028 D5). Every endpoint is role-gated with raw string literals —
 * never `@PermitAll`. Origination decisions and collateral registration are four-eyes (enforced in
 * the application service; collateral gating added in the ADR-0028 follow-up, issue #621).
 */
@Path("/api/v1/lending")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Loan origination, servicing, collateral and IFRS 9 provisioning")
@RolesAllowed("ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
@Suppress("LongParameterList")
class LendingResource(
    private val apply: ApplyForLoanUseCase,
    private val disburse: DisburseLoanUseCase,
    private val servicing: ServicingUseCase,
    private val repayments: RepayLoanUseCase,
    private val writeOff: WriteOffLoanUseCase,
    private val reschedule: RescheduleLoanUseCase,
    private val collateral: CollateralUseCase,
    private val provisioning: ProvisioningUseCase,
    private val terminate: com.openbank.lending.application.port.`in`.TerminateLoanUseCase,
    private val evidence: com.openbank.lending.application.port.out.LoanEvidencePort,
    private val identity: SecurityIdentity,
    private val clock: Clock,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {
    /**
     * The trusted acting principal for maker-checker controls: the authenticated JWT subject, never a
     * client-supplied field. Blank/anonymous identities are rejected downstream by the application service.
     */
    private fun actor(): String = identity.principal?.name.orEmpty()

    // --- Origination --------------------------------------------------------------------------------

    @POST
    @Path("/applications")
    @Operation(summary = "Submit a loan application (maker)")
    @Authorize(action = "lending.create", resource = "")
    suspend fun applyForLoan(
        request: LoanApplicationRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
    ): Response {
        // Idempotent replay (ADR-0297, #8351): a loan application has NO complete natural key —
        // a customer may legitimately apply twice for the same amount and product — so the replay
        // handle is the caller-supplied Idempotency-Key (X-Request-ID as fallback, both optional,
        // the pre-existing edge contract), scoped per party. A keyed retry replays the cached 201
        // and never stacks a duplicate SUBMITTED application into the origination graph.
        val requestKey = idempotencyKey?.takeIf { it.isNotBlank() } ?: xRequestId?.takeIf { it.isNotBlank() }
        // #10916: the key is bound to this request's fingerprint and reserved before the use case
        // runs — the same key with a different application answers 409 IDEMPOTENCY_KEY_REUSED.
        val requestHash = RequestFingerprints.of(objectMapper, "POST", APPLICATIONS_PATH, request)
        val storeKey = requestKey?.let { applyIdempotencyKey(request.partyId, it) }
        return idempotencyStore.submitOnce(storeKey, requestHash, APPLY_KEY_TTL_SECONDS) {
            try {
                val created = apply.apply(request, actor()).awaitSuspending()
                Response.status(HTTP_CREATED).entity(objectMapper.writeValueAsString(created))
                    .type(MediaType.APPLICATION_JSON).build()
            } catch (e: CancellationException) {
                // Never a 4xx: a cancelled request must propagate, not become a refusal.
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Same mapping as before: any use-case refusal is a 400 with the message.
                Response.status(400).entity(mapOf("error" to e.message)).build()
            }
        }
    }

    // --- Termination & early exit (ADR-0215) ---------------------------------------------------------

    @POST
    @Path("/loans/{id}/settlement-quote")
    @Operation(summary = "Issue a binding settlement quote for early repayment (ADR-0215 D2)")
    @Authorize(action = "lending.settlement.quote", resource = "#id")
    fun settlementQuote(@PathParam("id") id: UUID): Uni<Response> =
        terminate.requestSettlementQuote(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.status(HTTP_CREATED).entity(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/settle")
    @Operation(summary = "Settle the loan against a still-valid quote (expired quotes are refused)")
    @Authorize(action = "lending.settlement.execute", resource = "#id")
    fun settle(@PathParam("id") id: UUID): Uni<Response> =
        terminate.settle(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/withdrawal")
    @Operation(summary = "Statutory withdrawal inside the pack's cooling-off window (ADR-0215 D4)")
    @Authorize(action = "lending.withdrawal", resource = "#id")
    fun withdraw(@PathParam("id") id: UUID): Uni<Response> =
        terminate.withdraw(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/mark-delinquent")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Operation(summary = "Mark the loan delinquent (oldest unpaid installment past due)")
    @Authorize(action = "lending.delinquency.mark", resource = "#id")
    fun markDelinquent(@PathParam("id") id: UUID): Uni<Response> =
        terminate.markDelinquent(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/mark-defaulted")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Operation(summary = "Mark the loan defaulted (DPD crosses the pack's CRR Art. 178 threshold)")
    @Authorize(action = "lending.default.mark", resource = "#id")
    fun markDefaulted(@PathParam("id") id: UUID): Uni<Response> =
        terminate.markDefaulted(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/forbearance")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Operation(summary = "Record the mandatory forbearance assessment (ADR-0215 D1)")
    @Authorize(action = "lending.forbearance.record", resource = "#id")
    fun forbearance(
        @PathParam("id") id: UUID,
        assessment: com.openbank.lending.domain.model.ForbearanceAssessment,
    ): Uni<Response> = terminate.recordForbearance(com.openbank.libs.domain.identifiers.LoanId(id), assessment, actor())
        .map { Response.ok(it).build() }
        .onFailure().recoverWithItem { e ->
            Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
        }

    @POST
    @Path("/loans/{id}/termination/propose")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Operation(summary = "Propose bank-initiated termination (maker; ground from the pinned pack)")
    @Authorize(action = "lending.termination.propose", resource = "#id")
    fun proposeTermination(@PathParam("id") id: UUID, request: TerminationProposalRequest): Uni<Response> =
        terminate.proposeTermination(com.openbank.libs.domain.identifiers.LoanId(id), request.ground, actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/termination/decide")
    @RolesAllowed("ROLE_COMPLIANCE", "ROLE_ADMIN")
    @Operation(summary = "Decide a termination proposal (checker; must differ from maker)")
    @Authorize(action = "lending.termination.decide", resource = "#id")
    fun decideTermination(@PathParam("id") id: UUID, request: DecideTerminationRequest): Uni<Response> =
        terminate.decideTermination(com.openbank.libs.domain.identifiers.LoanId(id), request.approve, actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @POST
    @Path("/loans/{id}/accelerate")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Operation(summary = "Accelerate the loan after the notice period elapses (ADR-0215 D1)")
    @Authorize(action = "lending.acceleration.execute", resource = "#id")
    fun accelerate(@PathParam("id") id: UUID): Uni<Response> =
        terminate.accelerate(com.openbank.libs.domain.identifiers.LoanId(id), actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e ->
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }

    @GET
    @Path("/applications/{id}/evidence")
    @RolesAllowed("ROLE_COMPLIANCE", "ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Authorize(action = "lending.evidence.read", resource = "#id")
    @Operation(summary = "Ordered evidence bundle for one loan application (ADR-0214)")
    suspend fun evidence(@PathParam("id") id: UUID): Response {
        // ADR-0214 D3 / #11900: the bundle comes from the tamper-evident audit chain, read with the
        // caller's own token. No fallback to lending_outbox — that table is a delivery buffer and
        // is purged once delivered; a bundle silently assembled from whatever it still holds would
        // read as complete when it is not.
        val bundle = try {
            evidence.bundleFor(id.toString())
        } catch (e: com.openbank.lending.application.port.out.LoanEvidenceUnavailable) {
            val status = when (e.status) {
                HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> e.status
                else -> HTTP_SERVICE_UNAVAILABLE
            }
            return Response.status(status).entity(mapOf("error" to "evidence trail unavailable: ${e.message}")).build()
        }
        val events = bundle.events.map { event ->
            mapOf(
                "eventId" to event.eventId,
                "eventType" to event.eventType,
                "sourceService" to event.sourceService,
                "occurredAt" to event.occurredAt.toString(),
                "payload" to event.payload,
                "hashStatus" to event.hashStatus,
            )
        }
        return Response.ok(
            mapOf(
                "applicationId" to id.toString(),
                "attestation" to bundle.attestation,
                "tampered" to bundle.tampered,
                "truncated" to bundle.truncated,
                "eventCount" to events.size,
                "events" to events,
                "requestedBy" to actor(),
            ),
        ).build()
    }

    @POST
    @Path("/applications/{id}/advance")
    @Operation(summary = "Advance an application one step along the origination graph (ADR-0211)")
    @Authorize(action = "lending.advance", resource = "#id")
    fun advanceApplication(@PathParam("id") id: UUID): Uni<Response> = apply.advance(LoanApplicationId(id), actor())
        .map { Response.ok(it).build() }
        .onFailure(IllegalArgumentException::class.java)
        .recoverWithItem { e -> Response.status(HTTP_NOT_FOUND).entity(mapOf("error" to e.message)).build() }
        // A control refusal (decision state, missing decision): 409 with a machine code.
        .onFailure(OriginationRefusedException::class.java)
        .recoverWithItem { e -> refused(e as OriginationRefusedException) }
        .onFailure(IllegalStateException::class.java)
        .recoverWithItem { e -> Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build() }

    @POST
    @Path("/applications/{id}/decision")
    @Operation(summary = "Approve or reject an application (checker; must differ from maker)")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Authorize(action = "lending.approve", resource = "#id")
    fun decide(@PathParam("id") id: UUID, decision: DecisionRequest): Uni<Response> =
        apply.decide(LoanApplicationId(id), decision, actor())
            .map { Response.ok(it).build() }
            .onFailure(OriginationRefusedException::class.java)
            .recoverWithItem { e -> refused(e as OriginationRefusedException) }
            .onFailure().recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    @POST
    @Path("/applications/{id}/withdraw")
    @Operation(
        summary = "Withdraw an application before disbursement (operator; the customer withdraws " +
            "through the customer-edge intake route)",
    )
    @Authorize(action = "lending.withdraw", resource = "#id")
    suspend fun withdrawApplication(
        @PathParam("id") id: UUID,
        request: WithdrawApplicationRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        // #8351 money-path POST: the replay key is REQUIRED; libs-runtime maps the
        // IllegalArgumentException to 400, and the reserve below makes a retry replay the stored
        // outcome instead of re-running a transition the machine would now refuse.
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val requestHash = RequestFingerprints.of(objectMapper, "POST", "$APPLICATIONS_PATH/$id/withdraw", request)
        return idempotencyStore.submitOnce(
            originationCommandKey("withdraw", id, idempotencyKey),
            requestHash,
            ORIGINATION_KEY_TTL_SECONDS,
        ) {
            try {
                val withdrawn = apply.withdraw(LoanApplicationId(id), request, actor()).awaitSuspending()
                jsonResponse(withdrawn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OriginationRefusedException) {
                refused(e)
            } catch (e: IllegalArgumentException) {
                Response.status(HTTP_NOT_FOUND).entity(mapOf("error" to e.message)).build()
            } catch (e: IllegalStateException) {
                // The policy graph is the authority on which states may still be abandoned: the
                // machine's refusal (e.g. SIGNED or later, or a terminal state) answers 422.
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }
        }
    }

    @POST
    @Path("/applications/{id}/submit-documents")
    @Operation(summary = "Record document submission for an application in DOCS_REQUIRED")
    @Authorize(action = "lending.submitDocuments", resource = "#id")
    suspend fun submitDocuments(
        @PathParam("id") id: UUID,
        request: SubmitDocumentsRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val requestHash = RequestFingerprints.of(
            objectMapper,
            "POST",
            "$APPLICATIONS_PATH/$id/submit-documents",
            request,
        )
        return idempotencyStore.submitOnce(
            originationCommandKey("submitDocuments", id, idempotencyKey),
            requestHash,
            ORIGINATION_KEY_TTL_SECONDS,
        ) {
            try {
                val updated = apply.submitDocuments(LoanApplicationId(id), request, actor()).awaitSuspending()
                jsonResponse(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OriginationRefusedException) {
                refused(e)
            } catch (e: IllegalArgumentException) {
                Response.status(HTTP_NOT_FOUND).entity(mapOf("error" to e.message)).build()
            } catch (e: IllegalStateException) {
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }
        }
    }

    @POST
    @Path("/applications/{id}/sign")
    @Operation(
        summary = "Record the customer's signature on the offered contract; persists the artefact hash",
    )
    @Authorize(action = "lending.sign", resource = "#id")
    suspend fun sign(
        @PathParam("id") id: UUID,
        request: SignApplicationRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        require(!idempotencyKey.isNullOrBlank()) { "Idempotency-Key header is required" }
        val requestHash = RequestFingerprints.of(objectMapper, "POST", "$APPLICATIONS_PATH/$id/sign", request)
        return idempotencyStore.submitOnce(
            originationCommandKey("sign", id, idempotencyKey),
            requestHash,
            ORIGINATION_KEY_TTL_SECONDS,
        ) {
            try {
                val signed = apply.sign(LoanApplicationId(id), request, actor()).awaitSuspending()
                jsonResponse(signed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OriginationRefusedException) {
                refused(e)
            } catch (e: IllegalArgumentException) {
                Response.status(HTTP_NOT_FOUND).entity(mapOf("error" to e.message)).build()
            } catch (e: IllegalStateException) {
                Response.status(HTTP_UNPROCESSABLE).entity(mapOf("error" to e.message)).build()
            }
        }
    }

    /** The success body of an origination command: 200 with a JSON entity the store can replay. */
    private fun jsonResponse(body: Any): Response =
        Response.status(HTTP_OK).entity(objectMapper.writeValueAsString(body))
            .type(MediaType.APPLICATION_JSON).build()

    @GET
    @Path("/applications/{id}")
    @Operation(summary = "Get a loan application")
    @Authorize(action = "lending.read", resource = "#id")
    fun getApplication(@PathParam("id") id: UUID): Uni<Response> = apply.getApplication(LoanApplicationId(id))
        .map { it?.let { a -> Response.ok(a).build() } ?: Response.status(404).build() }

    // #3104 — non-suspend, so an absent `partyId` threw Intrinsics.checkNotNullParameter at the
    // method boundary and answered 500. Nullable + requireNotNull is the only shape in which a
    // guard runs at all; requireNotNull returns the value, so the expression body survives.
    @GET
    @Path("/applications")
    @Operation(summary = "List a party's loan applications")
    @Authorize(action = "lending.list", resource = "")
    fun listApplications(
        @QueryParam("partyId") partyId: UUID?,
        @QueryParam("limit") limit: Int?,
    ): Uni<List<LoanApplication>> {
        val id = requireNotNull(partyId) { "query parameter 'partyId' is required" }
        if (limit == null) return apply.listApplications(id)
        require(limit in 1..MAX_APPLICATION_LIST_LIMIT) {
            "limit must be between 1 and $MAX_APPLICATION_LIST_LIMIT"
        }
        return apply.listApplications(id, limit)
    }

    @GET
    @Path("/applications/recent")
    @Operation(summary = "Backoffice queue: newest applications fleet-wide, optionally one status (ADR-0230)")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK")
    @Authorize(action = "lending.list", resource = "")
    fun listRecentApplications(
        @QueryParam("status") status: String?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
    ) = apply.listRecentApplications(status, limit)

    @GET
    @Path("/applications/summary")
    @Operation(
        summary = "Per-state application totals across the whole book (issue #3294)",
        description = "The answer /applications/recent cannot give: that endpoint is a capped list " +
            "(1..100), so a count taken from it is 'of the newest N', never the book. Aggregated in " +
            "the database. Money totals are per CURRENCY — loan_application.currency is per row, so " +
            "one summed number would be CZK added to EUR.",
    )
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK")
    @Authorize(action = "lending.list", resource = "")
    fun summariseApplications(): Uni<List<ApplicationStateSummary>> = apply.summariseApplications()

    @GET
    @Path("/loans/summary")
    @Operation(
        summary = "Per-status loan-book totals (issue #3294)",
        description = "Companion to /applications/summary for the loan book. Totals are per currency.",
    )
    @RolesAllowed(
        "ROLE_VIEWER",
        "ROLE_OPERATOR",
        "ROLE_LENDING_OFFICER",
        "ROLE_CREDIT_RISK",
        "ROLE_COMPLIANCE",
        "ROLE_ADMIN",
    )
    @Authorize(action = "lending.list", resource = "")
    fun summariseLoans(): Uni<List<LoanStateSummary>> = servicing.summariseLoans()

    @POST
    @Path("/applications/{id}/disburse")
    @Operation(summary = "Disburse an approved application, booking the loan and its schedule")
    @RolesAllowed("ROLE_LENDING_OFFICER", "ROLE_ADMIN")
    @Authorize(action = "lending.disburse", resource = "#id")
    fun disburseLoan(@PathParam("id") id: UUID): Uni<Response> = disburse.disburse(LoanApplicationId(id), actor())
        .map { Response.status(HTTP_CREATED).entity(it).build() }
        .onFailure(OriginationRefusedException::class.java)
        .recoverWithItem { e -> refused(e as OriginationRefusedException) }
        .onFailure().recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    /** A coded control refusal. Deliberately carries no identities: the application GET, which is
     *  permission-filtered, is where a client reads who proposed or decided it. */
    private fun refused(e: OriginationRefusedException): Response =
        Response.status(HTTP_CONFLICT).entity(mapOf("error" to e.code, "message" to e.message)).build()

    // --- Servicing ----------------------------------------------------------------------------------

    @GET
    @Path("/loans/{id}")
    @Operation(summary = "Get a loan")
    // Read endpoint: widen past the class-level staff-only roles so the customer-edge (ROLE_OPERATOR)
    // can serve a customer their own loan. OPA (lending.read + operator-read-any / customer scoping)
    // and the edge's per-caller partyId ownership check remain the fine-grained gate.
    @RolesAllowed(
        "ROLE_VIEWER",
        "ROLE_OPERATOR",
        "ROLE_LENDING_OFFICER",
        "ROLE_CREDIT_RISK",
        "ROLE_COMPLIANCE",
        "ROLE_ADMIN",
    )
    @Authorize(action = "lending.read", resource = "#id")
    fun getLoan(@PathParam("id") id: UUID): Uni<Response> =
        servicing.getLoan(LoanId(id)).map { it?.let { l -> Response.ok(l).build() } ?: Response.status(404).build() }

    @GET
    @Path("/loans/{id}/schedule")
    @Operation(summary = "Get a loan's repayment schedule")
    @RolesAllowed(
        "ROLE_VIEWER",
        "ROLE_OPERATOR",
        "ROLE_LENDING_OFFICER",
        "ROLE_CREDIT_RISK",
        "ROLE_COMPLIANCE",
        "ROLE_ADMIN",
    )
    @Authorize(action = "lending.read", resource = "#id")
    fun getSchedule(@PathParam("id") id: UUID) = servicing.getSchedule(LoanId(id))

    // #3104 — see listApplications above.
    @GET
    @Path("/loans")
    @Operation(summary = "List a party's loans")
    @RolesAllowed(
        "ROLE_VIEWER",
        "ROLE_OPERATOR",
        "ROLE_LENDING_OFFICER",
        "ROLE_CREDIT_RISK",
        "ROLE_COMPLIANCE",
        "ROLE_ADMIN",
    )
    @Authorize(action = "lending.list", resource = "")
    fun listLoans(@QueryParam("partyId") partyId: UUID?) =
        servicing.listLoans(requireNotNull(partyId) { "query parameter 'partyId' is required" })

    @GET
    @Path("/loans/active")
    @Operation(summary = "Backoffice portfolio: active loans fleet-wide (ADR-0230)")
    @RolesAllowed(
        "ROLE_VIEWER",
        "ROLE_OPERATOR",
        "ROLE_LENDING_OFFICER",
        "ROLE_CREDIT_RISK",
        "ROLE_COMPLIANCE",
        "ROLE_ADMIN",
    )
    @Authorize(action = "lending.list", resource = "")
    fun listActiveLoans(@QueryParam("limit") @DefaultValue("50") limit: Int) = servicing.listActiveLoans(limit)

    @POST
    @Path("/loans/{id}/installments/{installmentId}/repay")
    @Operation(summary = "Record a repayment against an installment")
    @Authorize(action = "lending.repay", resource = "#id")
    fun repay(@PathParam("id") id: UUID, @PathParam("installmentId") installmentId: UUID): Uni<Response> =
        repayments.repayInstallment(LoanId(id), installmentId, actor())
            .map { Response.ok(it).build() }
            .onFailure(LoanRepaymentIncompleteException::class.java).recoverWithItem { _ -> repaymentIncomplete() }
            // Only these two carry a text written for the caller.
            .onFailure { it is LoanRepaymentRefusedException || it is IllegalArgumentException }
            .recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    @POST
    @Path("/loans/{id}/writeoff")
    @Operation(summary = "Write off an uncollectible loan's remaining exposure (credit-risk/compliance)")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
    @Authorize(action = "lending.writeoff", resource = "#id")
    fun writeOffLoan(@PathParam("id") id: UUID, request: WriteOffRequest): Uni<Response> =
        writeOff.writeOff(LoanId(id), request)
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    @POST
    @Path("/loans/{id}/reschedule")
    @Operation(summary = "Restructure a loan: replace its remaining schedule, optionally forgiving principal")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
    @Authorize(action = "lending.reschedule", resource = "#id")
    fun rescheduleLoan(@PathParam("id") id: UUID, request: RescheduleRequest): Uni<Response> =
        reschedule.reschedule(LoanId(id), request, actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    // --- Collateral (four-eyes: register is the maker, decide is a different checker) ---------------

    @POST
    @Path("/loans/{id}/collateral")
    @Operation(summary = "Register collateral against a loan (maker; PENDING until a checker approves it)")
    @Authorize(action = "lending.collateralRegister", resource = "#id")
    fun registerCollateral(@PathParam("id") id: UUID, request: CollateralRequest): Uni<Response> =
        collateral.register(LoanId(id), request, actor())
            .map { Response.status(HTTP_CREATED).entity(it).build() }
            .onFailure().recoverWithItem { e -> Response.status(400).entity(mapOf("error" to e.message)).build() }

    @POST
    @Path("/collateral/{id}/decision")
    @Operation(summary = "Approve or reject a pending collateral registration (checker; must differ from registrant)")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_ADMIN")
    @Authorize(action = "lending.collateralDecide", resource = "#id")
    fun decideCollateral(@PathParam("id") id: UUID, decision: CollateralDecisionRequest): Uni<Response> =
        collateral.decide(CollateralId(id), decision, actor())
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e -> Response.status(409).entity(mapOf("error" to e.message)).build() }

    @GET
    @Path("/loans/{id}/collateral")
    @Operation(summary = "List collateral registered against a loan (any status)")
    @Authorize(action = "lending.read", resource = "#id")
    fun listCollateral(@PathParam("id") id: UUID) = collateral.list(LoanId(id))

    // --- Provisioning (IFRS 9) ----------------------------------------------------------------------

    @GET
    @Path("/loans/{id}/provisioning")
    @Operation(summary = "IFRS 9 staging + ECL snapshot for a loan")
    @RolesAllowed("ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
    @Authorize(action = "lending.read", resource = "#id")
    fun provisioning(@PathParam("id") id: UUID, @QueryParam("asOf") asOf: String?): Uni<Response> =
        provisioning.assess(LoanId(id), asOf?.let { LocalDate.parse(it) } ?: LocalDate.now(clock))
            .map { Response.ok(it).build() }
            .onFailure().recoverWithItem { e -> Response.status(404).entity(mapOf("error" to e.message)).build() }

    private fun applyIdempotencyKey(partyId: UUID, requestKey: String) = "lending:apply:$partyId:$requestKey"

    /**
     * The per-command replay key for the ADR-0211 origination commands (#8351): scoped to the
     * application, the command, and the acting principal, so the same caller-supplied key under a
     * different body is caught by the request fingerprint (409 IDEMPOTENCY_KEY_REUSED), and another
     * principal's key is a different key entirely.
     */
    private fun originationCommandKey(command: String, id: UUID, requestKey: String) =
        "lending:$command:$id:${actor()}:$requestKey"

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val APPLY_KEY_TTL_SECONDS = 300L
        const val ORIGINATION_KEY_TTL_SECONDS = 300L
        const val APPLICATIONS_PATH = "/api/v1/lending/applications"
        const val HTTP_NOT_FOUND = 404
        const val HTTP_UNPROCESSABLE = 422
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_SERVICE_UNAVAILABLE = 503
        const val MAX_APPLICATION_LIST_LIMIT = 200
    }
}

data class TerminationProposalRequest(val ground: String)

data class DecideTerminationRequest(val approve: Boolean)
