// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.kyb.infrastructure.rest

import com.openbank.kyb.application.port.`in`.AcceptDisclosuresCommand
import com.openbank.kyb.application.port.`in`.AnswerQuestionnaireCommand
import com.openbank.kyb.application.port.`in`.AttestRepresentationCommand
import com.openbank.kyb.application.port.`in`.BusinessOnboardingUseCase
import com.openbank.kyb.application.port.`in`.ClaimInvitationCommand
import com.openbank.kyb.application.port.`in`.ConfirmExitCommand
import com.openbank.kyb.application.port.`in`.DecideMonitoringFindingCommand
import com.openbank.kyb.application.port.`in`.DisposeFindingCommand
import com.openbank.kyb.application.port.`in`.InviteCosignersCommand
import com.openbank.kyb.application.port.`in`.LookupCommand
import com.openbank.kyb.application.port.`in`.MakeDeclarationsCommand
import com.openbank.kyb.application.port.`in`.MatchInitiatorCommand
import com.openbank.kyb.application.port.`in`.PrepareAgreementCommand
import com.openbank.kyb.application.port.`in`.ProposeExitCommand
import com.openbank.kyb.application.port.`in`.RegistryLookupUseCase
import com.openbank.kyb.application.port.`in`.RegistrySearchUseCase
import com.openbank.kyb.application.port.`in`.RejectCaseCommand
import com.openbank.kyb.application.port.`in`.RepresentationAttestationUseCase
import com.openbank.kyb.application.port.`in`.ResolveReviewCommand
import com.openbank.kyb.application.port.`in`.SearchRegistryCommand
import com.openbank.kyb.application.port.`in`.SignCommand
import com.openbank.kyb.application.port.`in`.StartCaseCommand
import com.openbank.kyb.application.port.`in`.WithdrawExitCommand
import com.openbank.kyb.application.port.out.BeneficialOwnershipPort
import com.openbank.kyb.application.usecase.CaseCallerMismatchException
import com.openbank.kyb.application.usecase.CaseNotFoundException
import com.openbank.kyb.domain.model.CaseStatus
import com.openbank.kyb.domain.model.FindingDisposition
import com.openbank.kyb.domain.model.IdentifierScheme
import com.openbank.kyb.domain.model.LegalEntityIdentifier
import com.openbank.kyb.domain.model.RegistrySearchQuery
import com.openbank.kyb.domain.model.RepresentationMode
import com.openbank.kyb.infrastructure.rest.dto.AcceptDisclosuresRequest
import com.openbank.kyb.infrastructure.rest.dto.AttestRepresentationRequest
import com.openbank.kyb.infrastructure.rest.dto.AttestationResponse
import com.openbank.kyb.infrastructure.rest.dto.BusinessAgreementResponse
import com.openbank.kyb.infrastructure.rest.dto.CaseResponse
import com.openbank.kyb.infrastructure.rest.dto.ClaimInvitationRequest
import com.openbank.kyb.infrastructure.rest.dto.CompleteExitRequest
import com.openbank.kyb.infrastructure.rest.dto.DeclarationsRequest
import com.openbank.kyb.infrastructure.rest.dto.DisposeFindingRequest
import com.openbank.kyb.infrastructure.rest.dto.ExtractResponse
import com.openbank.kyb.infrastructure.rest.dto.InviteCosignersRequest
import com.openbank.kyb.infrastructure.rest.dto.LookupRequest
import com.openbank.kyb.infrastructure.rest.dto.MatchInitiatorRequest
import com.openbank.kyb.infrastructure.rest.dto.QuestionnairePrefillResponse
import com.openbank.kyb.infrastructure.rest.dto.QuestionnaireRequest
import com.openbank.kyb.infrastructure.rest.dto.RejectRequest
import com.openbank.kyb.infrastructure.rest.dto.RepresentationDecisionResponse
import com.openbank.kyb.infrastructure.rest.dto.ResolveReviewRequest
import com.openbank.kyb.infrastructure.rest.dto.SchemeResponse
import com.openbank.kyb.infrastructure.rest.dto.SearchHitResponse
import com.openbank.kyb.infrastructure.rest.dto.SearchResponse
import com.openbank.kyb.infrastructure.rest.dto.SignRequest
import com.openbank.kyb.infrastructure.rest.dto.StartCaseRequest
import com.openbank.kyb.infrastructure.rest.dto.UboResponse
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.security.Roles
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.net.URI
import java.time.LocalDate
import java.util.UUID

/**
 * Business onboarding API (ADR-0284). Reached by the customer edge with the shared M2M token plus
 * `X-Customer-Party-Id` — the authenticated human — and by the admin console for the review
 * queue. **The customer identity comes from that header on every customer route and never from
 * the body**: a body that names a different initiator is refused before any use case runs.
 * Whether the call is made for a customer comes from the verified token (`CustomerContext`,
 * #17843). The edge service account holds `ROLE_OPERATOR`, so a missing header is not staff reach.
 */
@Tag(name = "KYB", description = "Legal-entity verification and business onboarding (ADR-0284)")
@Path("/api/v1/kyb")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
@Suppress("TooManyFunctions") // one thin method per state transition of the case
class KybResource {

    @Inject lateinit var lookup: RegistryLookupUseCase

    @Inject lateinit var search: RegistrySearchUseCase

    @Inject lateinit var onboarding: BusinessOnboardingUseCase

    @Inject lateinit var ubo: BeneficialOwnershipPort

    @Inject lateinit var representation: RepresentationAttestationUseCase

    @Inject lateinit var identity: SecurityIdentity

    @Inject lateinit var customerContext: CustomerContextResolver

    @Inject lateinit var packs: com.openbank.kyb.infrastructure.registry.CountryPackRegistry

    @Inject lateinit var clock: java.time.Clock

    @GET
    @Path("/schemes")
    @Operation(
        summary = "Identifier schemes an applicant from a country may enter (national first, cross-border after)",
    )
    fun schemes(@QueryParam("country") country: String?): Response {
        val today = java.time.LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)
        val pack = packs.packFor(country, today)
        val list = when {
            pack != null -> pack.schemes
            country.isNullOrBlank() -> IdentifierScheme.entries.toList()
            else -> IdentifierScheme.forCountry(country)
        }
        return Response.ok(
            mapOf(
                "country" to country?.uppercase(),
                "pack" to
                    pack?.let {
                        mapOf(
                            "version" to it.version,
                            "registry" to it.registry.name,
                            "uboFallback" to it.uboRegister.fallback,
                            "supportsNameSearch" to it.registry.supportsNameSearch,
                        )
                    },
                "schemes" to list.map { SchemeResponse(it.name, it.country, it.displayName, it.checksum, example(it)) },
            ),
        ).build()
    }

    /**
     * Find a company by name and town (issue #9707). Reuses the `kyb.lookup` action on purpose:
     * it returns a strict subset of what `/lookup` returns (public-register data, less of it), and
     * a new action would need a `role_action_matrix` line, a `shared_m2m_matrix_write_grants`
     * entry and a ~79-bundle OPA restamp — a governance change for no extra exposure.
     *
     * Parameters are nullable and checked in the body: a non-null `String` query param is a 500
     * for the absent case, never a 400 (root CLAUDE.md, `nonnull-jaxrs-param-ratchet`).
     */
    @GET
    @Path("/registry/search")
    @Authorize(action = "kyb.lookup")
    @Operation(
        summary = "Find a company by name, optionally narrowed by town (404 when this register cannot search)",
    )
    suspend fun searchRegistry(
        @QueryParam("country") country: String?,
        @QueryParam("name") name: String?,
        @QueryParam("city") city: String?,
        @QueryParam("limit") limit: Int?,
    ): Response {
        val c = requireNotNull(country?.takeIf { it.isNotBlank() }) { "query parameter 'country' is required" }
        val n = requireNotNull(name?.takeIf { it.isNotBlank() }) { "query parameter 'name' is required" }
        val result = search.search(
            SearchRegistryCommand(
                country = c.uppercase(),
                name = n,
                city = city,
                limit = limit ?: RegistrySearchQuery.DEFAULT_LIMIT,
            ),
        ) ?: return Response.status(Response.Status.NOT_FOUND).entity(
            mapOf("error" to "the register for country '$c' does not support name search"),
        ).build()
        val pack = packs.packFor(c.uppercase(), LocalDate.now(clock))
        val hits = result.hits.map { h ->
            SearchHitResponse.from(h, h.legalFormCode?.let { code -> pack?.legalFormLabels?.get(code)?.get("cs") })
        }
        return Response.ok(SearchResponse(hits, result.totalMatches, result.tooManyMatches)).build()
    }

    @POST
    @Path("/lookup")
    @Authorize(action = "kyb.lookup")
    @Operation(
        summary = "Look a business identifier up in its public register (404 unknown, 503 register down)",
    )
    suspend fun lookup(request: LookupRequest?): Response {
        requireNotNull(request) { "request body is required" }
        val extract =
            lookup.lookup(LookupCommand(request.scheme(), request.identifier(), request.declared?.toCommand()))
                ?: return Response.status(Response.Status.NOT_FOUND).entity(
                    mapOf(
                        "error" to "no register record for this identifier",
                    ),
                ).build()
        return Response.ok(ExtractResponse.from(extract)).build()
    }

    @GET
    @Path("/ubo")
    @Authorize(action = "kyb.ubo.read")
    @Operation(
        summary = "Beneficial owners of a business identifier, as its jurisdiction's register states them",
    )
    suspend fun ubo(@QueryParam("scheme") scheme: String?, @QueryParam("identifier") identifier: String?): Response {
        // Nullable declarations, not `String`: JAX-RS injects null for an absent parameter, and a
        // non-null Kotlin parameter turns that into a 500 at offset 0 — the guard in the body would
        // be dead code (rules.yaml: nonnull-jaxrs-param-ratchet). libs-runtime maps
        // IllegalArgumentException to 400; never a service-local mapper (#526).
        requireNotNull(scheme) { "query parameter 'scheme' is required" }
        requireNotNull(identifier) { "query parameter 'identifier' is required" }
        val parsed = LegalEntityIdentifier.of(
            runCatching { IdentifierScheme.valueOf(scheme.uppercase()) }
                .getOrElse { throw IllegalArgumentException("unknown identifier scheme '$scheme'") },
            identifier,
            clock,
        )
        // Always 200. A finding whose source is UNAVAILABLE or SELF_DECLARATION is an ANSWER the
        // analyst has to act on, not an error: 404 here would read as "this company has no owners",
        // which is the one conclusion none of the three sources supports.
        return Response.ok(UboResponse.from(ubo.lookup(parsed))).build()
    }

    @POST
    @Path("/cases")
    @Authorize(action = "kyb.case.start", resource = "#request.initiatorPartyId")
    @Operation(summary = "Start a business onboarding case for the authenticated human as initiator")
    suspend fun start(
        request: StartCaseRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        requireNotNull(request) { "request body is required" }
        val initiator = requireNotNull(request.initiatorPartyId) { "initiatorPartyId is required" }
        requireCaller(customerContext.scope(customerPartyId), initiator)
        val lookupReq = LookupRequest(request.scheme, request.identifier, request.declared)
        val case = onboarding.start(
            StartCaseCommand(lookupReq.scheme(), lookupReq.identifier(), initiator, request.declared?.toCommand()),
        )
        return Response.created(
            URI.create("/api/v1/kyb/cases/${case.id}"),
        ).entity(CaseResponse.from(case, initiator)).build()
    }

    @GET
    @Path("/cases")
    @Authorize(action = "kyb.case.list")
    @Operation(summary = "Cases a party is involved in (customer), or by status (operator review queue)")
    suspend fun list(
        @QueryParam("partyId") partyId: UUID?,
        @QueryParam("status") status: String?,
        @QueryParam("page") @DefaultValue("0") page: Int,
        @QueryParam("size") @DefaultValue("20") size: Int,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        requireListScope(scope, partyId)
        if (partyId != null) {
            requireCaller(scope, partyId)
            return Response.ok(onboarding.listForParty(partyId).map { CaseResponse.from(it, partyId) }).build()
        }
        requireOperator()
        // #9038: absent status means the operator review queue (MANUAL_REVIEW), but an UNPARSEABLE
        // one used to silently substitute MANUAL_REVIEW too — a typo answered the WRONG list with
        // a 200. libs-runtime maps IllegalArgumentException to 400; never a service-local mapper
        // (#526).
        val st = status?.let {
            runCatching { CaseStatus.valueOf(it.uppercase()) }
                .getOrElse { _ -> throw IllegalArgumentException("unknown case status '$it'") }
        } ?: CaseStatus.MANUAL_REVIEW
        return Response.ok(
            onboarding.listByStatus(st, page.coerceAtLeast(0), size.coerceIn(1, MAX_PAGE)).map {
                CaseResponse.from(it, null)
            },
        ).build()
    }

    @GET
    @Path("/cases/{id}")
    @Authorize(action = "kyb.case.read", resource = "#id")
    suspend fun get(@PathParam("id") id: UUID, @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?): Response {
        val scope = customerContext.scope(customerPartyId)
        if (scope is CustomerScope.MissingCustomer) return notFound()
        val viewer = (scope as? CustomerScope.Customer)?.partyId
        // A customer read must not tell a missing case from a foreign one. Loading first threw
        // CASE_NOT_FOUND, whose body names the id; a foreign existing case already used notFound().
        val case = try {
            onboarding.get(id)
        } catch (missing: CaseNotFoundException) {
            if (viewer != null) return notFound()
            throw missing
        }
        if (viewer != null) {
            val involved =
                case.initiatorPartyId == viewer || case.signers.any { it.partyId == viewer }
            if (!involved) return notFound()
        } else {
            requireOperator()
        }
        // Where each subject stands with the registry is the operator's to see, on this one-case read only.
        val registry = if (viewer == null) onboarding.monitoringStates(id) else emptyMap()
        return Response.ok(CaseResponse.from(case, viewer, registry)).build()
    }

    @POST
    @Path("/cases/{id}/initiator")
    @Authorize(action = "kyb.case.match-initiator", resource = "#id")
    @Operation(summary = "The initiator states which listed representative they are (or that they are not listed)")
    suspend fun matchInitiator(
        @PathParam("id") id: UUID,
        request: MatchInitiatorRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        requireNotNull(request) { "request body is required" }
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val case = onboarding.matchInitiator(
            MatchInitiatorCommand(
                id,
                caller,
                request.representativeIndex,
                request.claimedName?.trim().orEmpty(),
                request.dateOfBirth,
            ),
        )
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @POST
    @Path("/cases/{id}/cosigners")
    @Authorize(action = "kyb.case.invite", resource = "#id")
    @Operation(
        summary = "Invite listed representatives to co-sign; returns their invitation tokens to the initiator only",
    )
    suspend fun inviteCosigners(
        @PathParam("id") id: UUID,
        request: InviteCosignersRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        requireNotNull(request) { "request body is required" }
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val case = onboarding.inviteCosigners(
            InviteCosignersCommand(id, caller, request.representativeIndexes.orEmpty()),
        )
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @POST
    @Path("/invitations/{token}/claim")
    @Authorize(action = "kyb.invitation.claim")
    @Operation(summary = "An invited representative, now identity-verified, binds their own party to the case")
    suspend fun claim(
        @PathParam("token") token: String,
        request: ClaimInvitationRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        val claimant = request?.partyId ?: (scope as? CustomerScope.Customer)?.partyId
        val caller = requireCustomer(claimant)
        requireCaller(scope, caller)
        val case = onboarding.claimInvitation(ClaimInvitationCommand(token, caller))
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    // --- AML questionnaire, declarations, agreement (business-contract spec, W2) -------------

    @PUT
    @Path("/cases/{id}/questionnaire")
    @Authorize(action = "kyb.case.questionnaire", resource = "#id")
    @Operation(summary = "Answer the company's AML / FATCA / CRS questionnaire (initiator or signer)")
    suspend fun questionnaire(
        @PathParam("id") id: UUID,
        request: QuestionnaireRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val q = requireNotNull(request) { "request body is required" }.toDomain()
        val case = onboarding.answerQuestionnaire(AnswerQuestionnaireCommand(id, caller, q))
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @GET
    @Path("/cases/{id}/questionnaire/prefill")
    @Authorize(action = "kyb.case.questionnaire", resource = "#id")
    @Operation(
        summary = "People already known as customers and the caller's previous questionnaire, to pre-fill the forms",
    )
    suspend fun questionnairePrefill(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val prefill = onboarding.questionnairePrefill(id, caller)
        return Response.ok(QuestionnairePrefillResponse.from(prefill, caller)).build()
    }

    @PUT
    @Path("/cases/{id}/declarations")
    @Authorize(action = "kyb.case.declarations", resource = "#id")
    @Operation(summary = "Confirm the beneficial owners, declare PEP status and truthfulness")
    suspend fun declarations(
        @PathParam("id") id: UUID,
        request: DeclarationsRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val d = requireNotNull(request) { "request body is required" }.toDomain()
        val case = onboarding.makeDeclarations(MakeDeclarationsCommand(id, caller, d))
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @POST
    @Path("/cases/{id}/agreement")
    // No body: a client that sends none also sends no Content-Type, which the class-level JSON
    // @Consumes would answer with 415.
    @Consumes(MediaType.WILDCARD)
    @Authorize(action = "kyb.case.agreement", resource = "#id")
    @Operation(summary = "Render (idempotently) the business framework agreement and its signature ceremony")
    suspend fun agreement(
        @PathParam("id") id: UUID,
        @QueryParam("lang") lang: String?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val language = lang?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LANG
        val view = onboarding.prepareAgreement(PrepareAgreementCommand(id, caller, language))
        return Response.ok(BusinessAgreementResponse.from(view)).build()
    }

    @POST
    @Path("/cases/{id}/agreement/accept")
    @Authorize(action = "kyb.case.agreement", resource = "#id")
    @Operation(summary = "Accept the agreement's disclosure documents, bound to code, version and sha256")
    suspend fun acceptAgreement(
        @PathParam("id") id: UUID,
        request: AcceptDisclosuresRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val accepted = requireNotNull(request) { "request body is required" }.toDomain()
        val case = onboarding.acceptDisclosures(AcceptDisclosuresCommand(id, caller, accepted))
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @POST
    @Path("/cases/{id}/sign")
    @Authorize(action = "kyb.case.sign", resource = "#id")
    @Operation(
        summary = "Record one signer's signature: signatureRef must be the case's ceremony id, and " +
            "document-service must record the caller as SIGNED in it",
    )
    suspend fun sign(
        @PathParam("id") id: UUID,
        request: SignRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        val ref = requireNotNull(request?.signatureRef?.takeIf { it.isNotBlank() }) { "signatureRef is required" }
        val case = onboarding.sign(SignCommand(id, caller, ref))
        return Response.ok(CaseResponse.from(case, caller)).build()
    }

    @POST
    @Path("/cases/{id}/abandon")
    @Authorize(action = "kyb.case.abandon", resource = "#id")
    suspend fun abandon(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val caller = requireCustomer(customerContext.scope(customerPartyId))
        return Response.ok(CaseResponse.from(onboarding.abandon(id, caller), caller)).build()
    }

    // --- operator review -------------------------------------------------------------------

    @POST
    @Path("/cases/{id}/review/resolve")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    @Authorize(action = "kyb.case.review.resolve", resource = "#id")
    @Operation(summary = "Operator confirms a manually attested extract / power of attorney and sets the signer count")
    suspend fun resolveReview(@PathParam("id") id: UUID, request: ResolveReviewRequest?): Response {
        val required = requireNotNull(request?.requiredSignatures) { "requiredSignatures is required" }
        val case = onboarding.resolveReview(
            ResolveReviewCommand(
                id,
                required,
                identity.principal?.name ?: "operator",
                request.requiredSignerRoles.orEmpty(),
            ),
        )
        return Response.ok(CaseResponse.from(case, null)).build()
    }

    // --- representation attestation (#9711) --------------------------------------------------

    @GET
    @Path("/representation/{scheme}/{identifier}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    @Authorize(action = "kyb.case.review.resolve")
    @Operation(summary = "What the attestation store says about this entity's CURRENT register rule text")
    suspend fun representationDecision(
        @PathParam("scheme") scheme: String?,
        @PathParam("identifier") identifier: String?,
    ): Response {
        requireNotNull(scheme) { "path parameter 'scheme' is required" }
        requireNotNull(identifier) { "path parameter 'identifier' is required" }
        val decision = representation.decisionFor(IdentifierScheme.valueOf(scheme.uppercase()), identifier)
            ?: return Response.status(Response.Status.NOT_FOUND).build()
        return Response.ok(RepresentationDecisionResponse.from(decision)).build()
    }

    @POST
    @Path("/representation/{scheme}/{identifier}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    @Authorize(action = "kyb.case.review.resolve")
    @Operation(summary = "Operator confirms how this entity is represented; supersedes any earlier confirmation")
    suspend fun attestRepresentation(
        @PathParam("scheme") scheme: String?,
        @PathParam("identifier") identifier: String?,
        request: AttestRepresentationRequest?,
    ): Response {
        requireNotNull(scheme) { "path parameter 'scheme' is required" }
        requireNotNull(identifier) { "path parameter 'identifier' is required" }
        val signers = requireNotNull(request?.confirmedSigners) { "confirmedSigners is required" }
        val hash = requireNotNull(request.ruleTextHash) { "ruleTextHash is required" }
        val mode = request.confirmedMode?.let { RepresentationMode.valueOf(it.name) }
        if (mode != null && !ServiceAccountIdentity.isHumanStaff(identity)) {
            throw ForbiddenException("confirmed representation mode requires an authenticated staff reviewer")
        }
        val attested = representation.attest(
            AttestRepresentationCommand(
                scheme = IdentifierScheme.valueOf(scheme.uppercase()),
                identifier = identifier,
                ruleTextHash = hash,
                confirmedSigners = signers,
                confirmedRoles = request.confirmedRoles.orEmpty(),
                operator = identity.principal?.name ?: "operator",
                note = request.note,
                confirmedMode = mode,
            ),
        )
        return Response.ok(AttestationResponse.from(attested)).build()
    }

    @GET
    @Path("/representation/{scheme}/{identifier}/history")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    @Authorize(action = "kyb.case.review.resolve")
    @Operation(summary = "Every confirmation ever made for this entity, superseded ones included")
    suspend fun representationHistory(
        @PathParam("scheme") scheme: String?,
        @PathParam("identifier") identifier: String?,
    ): Response {
        requireNotNull(scheme) { "path parameter 'scheme' is required" }
        requireNotNull(identifier) { "path parameter 'identifier' is required" }
        val rows = representation.history(IdentifierScheme.valueOf(scheme.uppercase()), identifier)
        return Response.ok(rows.map { AttestationResponse.from(it) }).build()
    }

    @POST
    @Path("/cases/{id}/screening/findings/{subjectKey}/disposition")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    // Authorised under the review action: kyb_rest_ext.rego grants staff exactly that and excludes
    // service accounts, and a new action name would be denied until the policy bundle names it.
    @Authorize(action = "kyb.case.review.resolve", resource = "#id")
    @Operation(summary = "Operator decides one screening finding (false positive, or confirmed)")
    suspend fun disposeFinding(
        @PathParam("id") id: UUID,
        @PathParam("subjectKey") subjectKey: String,
        request: DisposeFindingRequest?,
    ): Response {
        requireOperator()
        val disposition = requireNotNull(request?.disposition) { "disposition is required" }.let {
            runCatching { FindingDisposition.valueOf(it.uppercase()) }
                .getOrElse { _ -> throw IllegalArgumentException("unknown disposition '$it'") }
        }
        // The decider is the authenticated principal. No identity, no decision.
        val operator = requireNotNull(identity.principal?.name?.takeIf { it.isNotBlank() }) {
            "an authenticated operator is required"
        }
        val case = onboarding.disposeFinding(
            DisposeFindingCommand(
                id,
                subjectKey,
                disposition,
                requireNotNull(request.reason) {
                    "reason is required"
                },
                operator,
            ),
        )
        return Response.ok(CaseResponse.from(case, null)).build()
    }

    @POST
    @Path("/cases/{id}/monitoring/findings/{findingId}/disposition")
    @RolesAllowed(Roles.KYC_REVIEWER)
    // Its own action (#16028 item 3): deciding whether a listed person IS this customer's
    // subject is not resolving an onboarding review, and the audit trail must say which it was.
    // Granted to human reviewer roles only; until rules.yaml grants it the policy denies it,
    // which is harmless only because monitoring is switched off and no finding can exist.
    @Authorize(action = "kyb.monitoring.finding.decide", resource = "#id")
    @Operation(summary = "Operator decides one finding of ongoing monitoring on an approved case")
    suspend fun decideMonitoringFinding(
        @PathParam("id") id: UUID,
        @PathParam("findingId") findingId: UUID,
        request: DisposeFindingRequest?,
    ): Response {
        requireMonitoringReviewer()
        val disposition = requireNotNull(request?.disposition) { "disposition is required" }.let {
            runCatching { FindingDisposition.valueOf(it.uppercase()) }
                .getOrElse { _ -> throw IllegalArgumentException("unknown disposition '$it'") }
        }
        val case = onboarding.decideMonitoringFinding(
            DecideMonitoringFindingCommand(
                id,
                findingId,
                disposition,
                requireNotNull(request.reason) { "reason is required" },
                operator(),
            ),
        )
        return Response.ok(CaseResponse.from(case, null, onboarding.monitoringStates(id))).build()
    }

    /**
     * The operators' queue of monitoring holds, oldest first: a finding awaiting a decision, or a
     * confirmed sanctions match whose exit is not yet recorded. Its own route and action (#16028
     * item 3) rather than a filter of the case list, which customers also call. Refused for ANY
     * request made on a customer's behalf before anything is looked up, so its answer to an
     * applicant cannot depend on whether a finding exists.
     */
    @GET
    @Path("/monitoring/holds")
    @RolesAllowed(Roles.KYC_REVIEWER)
    @Authorize(action = "kyb.monitoring.queue.list")
    @Operation(summary = "Operators' queue of cases ongoing monitoring holds")
    suspend fun monitoringHolds(
        @QueryParam("page") @DefaultValue("0") page: Int,
        @QueryParam("size") @DefaultValue("20") size: Int,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        if (scope != CustomerScope.Unscoped) {
            throw CaseCallerMismatchException("the monitoring queue is an operator route")
        }
        requireMonitoringReviewer()
        return Response.ok(
            onboarding.listMonitoringHolds(page.coerceAtLeast(0), size.coerceIn(1, MAX_PAGE)).map {
                CaseResponse.from(it, null)
            },
        ).build()
    }

    @POST
    @Path("/cases/{id}/monitoring/exit/propose")
    @RolesAllowed(Roles.KYC_REVIEWER)
    @Authorize(action = "kyb.monitoring.exit.propose", resource = "#id")
    @Operation(summary = "A reviewer proposes that the exit a confirmed sanctions match requires has been carried out")
    suspend fun proposeExit(@PathParam("id") id: UUID, request: CompleteExitRequest?): Response {
        requireMonitoringReviewer()
        val evidence = requireNotNull(request?.evidence) { "evidence is required" }
        val case = onboarding.proposeExit(ProposeExitCommand(id, evidence, staff()))
        return Response.ok(CaseResponse.from(case, null, onboarding.monitoringStates(id))).build()
    }

    /**
     * A DIFFERENT reviewer confirms the pending proposal (four-eyes); only this ends monitoring.
     * Its own action, separate from proposing, so the two halves can be granted apart.
     */
    @POST
    @Path("/cases/{id}/monitoring/exit/complete")
    @RolesAllowed(Roles.KYC_REVIEWER)
    @Authorize(action = "kyb.monitoring.exit.confirm", resource = "#id")
    @Operation(summary = "A second reviewer confirms the proposed exit; monitoring ends")
    suspend fun completeExit(@PathParam("id") id: UUID, request: CompleteExitRequest?): Response {
        requireMonitoringReviewer()
        val evidence = requireNotNull(request?.evidence) { "evidence is required" }
        val case = onboarding.confirmExit(ConfirmExitCommand(id, evidence, staff()))
        return Response.ok(CaseResponse.from(case, null, onboarding.monitoringStates(id))).build()
    }

    /**
     * The proposer — the same PERSON, from any of their accounts — withdraws the pending exit
     * proposal so a corrected one can be made. Nobody else can; another reviewer waits for expiry.
     */
    @POST
    @Path("/cases/{id}/monitoring/exit/withdraw")
    @RolesAllowed(Roles.KYC_REVIEWER)
    @Authorize(action = "kyb.monitoring.exit.withdraw", resource = "#id")
    @Operation(summary = "The proposer withdraws their pending exit proposal")
    suspend fun withdrawExit(@PathParam("id") id: UUID): Response {
        requireMonitoringReviewer()
        val case = onboarding.withdrawExit(WithdrawExitCommand(id, staff()))
        return Response.ok(CaseResponse.from(case, null, onboarding.monitoringStates(id))).build()
    }

    /**
     * The acting reviewer as a PERSON, from the verified token: person id and second factor. Four-eyes
     * compares the person id; a token without one can neither propose nor confirm.
     */
    private fun staff(): StaffIdentity {
        operator()
        return StaffIdentities.from(identity.principal as? JsonWebToken)
    }

    /** The decider is the authenticated principal. No identity, no decision. */
    private fun operator(): String = requireNotNull(identity.principal?.name?.takeIf { it.isNotBlank() }) {
        "an authenticated operator is required"
    }

    @POST
    @Path("/cases/{id}/reject")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, Roles.KYC)
    @Authorize(action = "kyb.case.reject", resource = "#id")
    suspend fun reject(@PathParam("id") id: UUID, request: RejectRequest?): Response {
        val reason =
            requireNotNull(
                request?.reason?.takeIf {
                    it.length >= MIN_REASON
                },
            ) { "reason of at least $MIN_REASON characters is required" }
        val case = onboarding.reject(RejectCaseCommand(id, reason, identity.principal?.name ?: "operator"))
        return Response.ok(CaseResponse.from(case, null)).build()
    }

    private fun requireCustomer(customerPartyId: UUID?): UUID = customerPartyId
        ?: throw CaseCallerMismatchException("$CUSTOMER_PARTY_HEADER header is required on customer routes")

    private fun requireCustomer(scope: CustomerScope): UUID = when (scope) {
        is CustomerScope.Customer -> scope.partyId
        CustomerScope.Unscoped, CustomerScope.MissingCustomer ->
            throw CaseCallerMismatchException("$CUSTOMER_PARTY_HEADER header is required on customer routes")
    }

    /**
     * A customer-acting token with no header is refused (#17843): the edge holds ROLE_OPERATOR, so
     * treating a missing header as staff reach would let that token start, list, or read any case.
     * Staff and other machine callers stay unscoped and keep the operator role check.
     */
    /**
     * A customer-scoped list names the party it acts for. Omitting `partyId` must not fall through
     * to the operator queue: the edge service account holds ROLE_OPERATOR.
     */
    private fun requireListScope(scope: CustomerScope, partyId: UUID?) {
        if (scope is CustomerScope.MissingCustomer) {
            throw CaseCallerMismatchException("customer party header is required")
        }
        if (scope is CustomerScope.Customer && partyId == null) {
            throw CaseCallerMismatchException("partyId is required on a customer-scoped list")
        }
    }

    private fun requireCaller(scope: CustomerScope, claimed: UUID) {
        when (scope) {
            is CustomerScope.Customer ->
                if (scope.partyId != claimed) {
                    throw CaseCallerMismatchException("party $claimed is not the authenticated customer")
                }
            CustomerScope.Unscoped -> requireOperator()
            CustomerScope.MissingCustomer ->
                throw CaseCallerMismatchException("customer party header is required")
        }
    }

    /**
     * Monitoring decisions are a KYC reviewer's (#16028 item 3): a human role no service account
     * holds in any realm. Checked here as well as by `@RolesAllowed`, like [requireOperator].
     */
    private fun requireMonitoringReviewer() {
        if (Roles.KYC_REVIEWER !in identity.roles) throw CaseCallerMismatchException("KYC reviewer role required")
    }

    private fun requireOperator() {
        if (!identity.roles.any { it == Roles.OPERATOR || it == Roles.ADMIN || it == Roles.KYC }) {
            throw CaseCallerMismatchException("operator role required")
        }
    }

    private fun notFound() =
        Response.status(Response.Status.NOT_FOUND).entity(mapOf("error" to "case not found")).build()

    private fun example(scheme: IdentifierScheme) = when (scheme) {
        IdentifierScheme.CZ_ICO, IdentifierScheme.SK_ICO -> "12345678"
        IdentifierScheme.PL_NIP, IdentifierScheme.PL_KRS -> "1234567890"
        IdentifierScheme.DE_HRB -> "HRB12345"
        IdentifierScheme.AT_FN -> "FN123456A"
        IdentifierScheme.GB_CRN -> "01234567"
        IdentifierScheme.FR_SIREN, IdentifierScheme.DUNS -> "123456789"
        IdentifierScheme.NL_KVK -> "12345678"
        IdentifierScheme.LEI -> "315700N6RX2TO0QO8T71"
        IdentifierScheme.EUID -> "CZOR.12345678"
        IdentifierScheme.EU_VAT -> "CZ12345679"
    }

    companion object {
        const val CUSTOMER_PARTY_HEADER = "X-Customer-Party-Id"
        private const val MAX_PAGE = 100
        private const val MIN_REASON = 10
        private const val DEFAULT_LANG = "cs"
    }
}
