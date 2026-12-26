// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Typed client for consent-service's REST surface (`/api/v1/consents`). Calls carry an M2M bearer via
 * [OidcClientRequestReactiveFilter] (oidc-client `openbank-services`); consent-service grants that
 * principal the read and the validation by identity.
 */
@RegisterRestClient(configKey = "consent-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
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
}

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

/** The guarded calls: both are questions, so a retry repeats nothing. No fallback answers. */
@ApplicationScoped
class ConsentServiceGateway(@RestClient private val rest: ConsentServiceRestClient) {

    /** `null` for consent-service's own 404; decided here so that an unknown id never opens the circuit. */
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(READ_TIMEOUT_MS)
    suspend fun find(consentId: String): ConsentRestResponse? = try {
        rest.getById(consentId).awaitSuspending()
    } catch (e: WebApplicationException) {
        if (e.response.status != Response.Status.NOT_FOUND.statusCode) throw e
        null
    }

    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(VALIDATE_TIMEOUT_MS)
    suspend fun validate(consentId: String, request: ValidateConsentRestRequest): ConsentValidationRestResponse =
        rest.validate(consentId, request).awaitSuspending()
}

/**
 * [ConsentServiceClient] on consent-service. Creating and revoking a consent are not connected yet
 * (#15016) and refuse: a consent id that consent-service does not know would be a false receipt.
 */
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

    override suspend fun createConsent(
        partyId: String,
        granteeId: String,
        granteeName: String,
        scopes: Set<String>,
        accountIbans: List<String>?,
        validUntil: LocalDate,
        redirectUri: String?,
        tppTransactionId: String?,
        ipAddress: String?,
    ): String = throw UpstreamUnavailableException("consent creation")

    override suspend fun revokeConsent(consentId: String, granteeId: String): Unit =
        throw UpstreamUnavailableException("consent revocation")

    private companion object {
        const val UPSTREAM = "consent-service"
    }
}
