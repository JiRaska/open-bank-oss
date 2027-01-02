// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.NewConsent
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Typed client for consent-service's REST surface (`/api/v1/consents`). Principal: Keycloak
 * client `openbank-psd2` (named oidc-client `m2m`), which consent-service confines to third-party consents.
 */
@RegisterRestClient(configKey = "consent-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/consents")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface ConsentServiceRestClient {

    @GET
    @Path("/{id}")
    fun getById(@PathParam("id") id: String): Uni<ConsentRestResponse>

    @POST
    @Path("/{id}/validate")
    fun validate(@PathParam("id") id: String, request: ValidateConsentRestRequest): Uni<ConsentValidationRestResponse>

    @POST
    fun create(request: CreateConsentRestRequest): Uni<ConsentRestResponse>

    @POST
    @Path("/{id}/activate")
    fun activate(@PathParam("id") id: String, @QueryParam("scaSessionId") scaSessionId: UUID): Uni<ConsentRestResponse>

    @POST
    @Path("/{id}/reject")
    fun reject(@PathParam("id") id: String, @QueryParam("reason") reason: String): Uni<ConsentRestResponse>

    @DELETE
    @Path("/{id}")
    fun revoke(
        @PathParam("id") id: String,
        @QueryParam("partyId") partyId: String,
        @QueryParam("granteeId") granteeId: String,
        request: RevokeConsentRestRequest,
    ): Uni<ConsentRestResponse>
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CreateConsentRestRequest(
    val partyId: String,
    val granteeId: String,
    val granteeType: String,
    val granteeName: String,
    val scopes: Set<String>,
    val accountIbans: List<String>,
    val validTo: OffsetDateTime,
    val redirectUri: String?,
    val tppTransactionId: String,
)

data class RevokeConsentRestRequest(val reason: String)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ConsentRestResponse(
    val id: String,
    val partyId: String,
    val granteeId: String,
    val granteeType: String,
    val status: String,
    val scopes: Set<String>,
    val accountIbans: List<String>?,
    val validTo: OffsetDateTime,
)

/**
 * Wire contract of consent-service's `POST /{id}/validate` body (`ValidateConsentRequest`):
 * `requiredScope` is a `ConsentScope` enum on the provider — sent here as its exact name string
 * (the psd2 facade already passes `ACCOUNTS_READ`/`BALANCES_READ`/… which are the enum names).
 */
data class ValidateConsentRestRequest(val granteeId: String, val requiredScope: String, val accountIban: String?)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ConsentValidationRestResponse(val valid: Boolean, val reason: String?, val code: String?)

private const val READ_TIMEOUT_MS = 3000L
private const val VALIDATE_TIMEOUT_MS = 2000L
private const val CHANGE_TIMEOUT_MS = 5000L

/** The guarded calls. Questions are retried; changes are sent once, and the caller reads the result. */
@ApplicationScoped
class ConsentServiceGateway(@RestClient private val rest: ConsentServiceRestClient) {

    /** `null` for consent-service's own 404; decided here so that an unknown id never opens the circuit. */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Consent lookup has a 3 s read timeout")
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(READ_TIMEOUT_MS)
    suspend fun find(consentId: String): ConsentRestResponse? = try {
        rest.getById(consentId).awaitSuspending()
    } catch (e: WebApplicationException) {
        if (e.response.status != Response.Status.NOT_FOUND.statusCode) throw e
        null
    }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Validate consent within the 2 s read budget without a bulkhead",
    )
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(VALIDATE_TIMEOUT_MS)
    suspend fun validate(consentId: String, request: ValidateConsentRestRequest): ConsentValidationRestResponse =
        rest.validate(consentId, request).awaitSuspending()

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Consent changes have a 5 s timeout and must not be replayed",
    )
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(CHANGE_TIMEOUT_MS)
    suspend fun create(request: CreateConsentRestRequest): ConsentRestResponse = rest.create(request).awaitSuspending()

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Consent changes have a 5 s timeout and must not be replayed",
    )
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(CHANGE_TIMEOUT_MS)
    suspend fun activate(consentId: String, challengeId: UUID) = settling { rest.activate(consentId, challengeId) }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Consent changes have a 5 s timeout and must not be replayed",
    )
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(CHANGE_TIMEOUT_MS)
    suspend fun reject(consentId: String, reason: String) = settling { rest.reject(consentId, reason) }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Consent changes have a 5 s timeout and must not be replayed",
    )
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(CHANGE_TIMEOUT_MS)
    suspend fun revoke(consent: ConsentSnapshot, request: RevokeConsentRestRequest) {
        rest.revoke(consent.consentId, consent.partyId, consent.granteeId, request).awaitSuspending()
    }

    /**
     * A refused transition means the consent is no longer (or not yet) in that state, for example because a
     * concurrent request made it first. That is an answer: the caller re-reads the consent and reports it.
     */
    private suspend fun settling(call: () -> Uni<ConsentRestResponse>) {
        try {
            call().awaitSuspending()
        } catch (e: WebApplicationException) {
            if (e.response.status !in REFUSED_TRANSITION) throw e
        }
    }

    private companion object {
        /** 409: not in that state; 422: the challenge does not approve this consent. */
        val REFUSED_TRANSITION = setOf(409, 422)
    }
}

/** [ConsentServiceClient] on consent-service. */
@ApplicationScoped
class RestConsentServiceClient(private val gateway: ConsentServiceGateway) : ConsentServiceClient {

    override suspend fun getConsent(consentId: String): ConsentSnapshot? = authoritative(UPSTREAM) {
        gateway.find(consentId)?.let {
            ConsentSnapshot(
                consentId = it.id,
                partyId = it.partyId,
                granteeId = it.granteeId,
                granteeType = it.granteeType,
                status = it.status,
                scopes = it.scopes,
                accountIbans = it.accountIbans.orEmpty(),
                validTo = it.validTo,
            )
        }
    }

    override suspend fun validateConsent(consentId: String, granteeId: String, scope: String, iban: String?): Boolean =
        authoritative(UPSTREAM) {
            gateway.validate(consentId, ValidateConsentRestRequest(granteeId, scope, iban)).valid
        }

    override suspend fun createConsent(consent: NewConsent): String = authoritative(UPSTREAM) {
        val created = gateway.create(
            CreateConsentRestRequest(
                partyId = consent.partyId,
                granteeId = consent.granteeId,
                granteeType = "TPP",
                granteeName = consent.granteeName,
                scopes = consent.scopes,
                accountIbans = consent.accountIbans,
                // The last day counts in full, and is still the day the PSU and the TPP are shown.
                validTo = consent.validUntil.plusDays(1).atStartOfDay().minusSeconds(1).atOffset(ZoneOffset.UTC),
                redirectUri = consent.redirectUri,
                tppTransactionId = consent.requestId,
            ),
        )
        // Anything but a consent that still waits for the PSU is not what was asked for.
        check(created.status == "PENDING_SCA") { "a new consent must await the PSU's approval" }
        created.id
    }

    override suspend fun activateConsent(consentId: String, challengeId: UUID) =
        authoritative(UPSTREAM) { gateway.activate(consentId, challengeId) }

    override suspend fun rejectConsent(consentId: String, reason: String) =
        authoritative(UPSTREAM) { gateway.reject(consentId, reason) }

    override suspend fun revokeConsent(consent: ConsentSnapshot) = authoritative(UPSTREAM) {
        gateway.revoke(consent, RevokeConsentRestRequest("Deleted by the third party"))
    }

    private companion object {
        const val UPSTREAM = "consent-service"
    }
}
