// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.swift.application.port.out.AccountStandingPort
import com.openbank.swift.application.port.out.DebtorStanding
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** Fail-closed adapter: whatever goes wrong here is [DebtorStanding.UNAVAILABLE], never a permission to debit. */
@ApplicationScoped
class AccountStandingAdapter(@RestClient private val client: AccountServiceClient) : AccountStandingPort {

    @Inject
    lateinit var self: AccountStandingAdapter

    private val log = Logger.getLogger(AccountStandingAdapter::class.java)

    @Suppress("TooGenericExceptionCaught")
    override suspend fun debtorStanding(accountId: UUID): DebtorStanding = try {
        self.readWithResilience(accountId)?.toDebtorStanding(accountId) ?: DebtorStanding.REFUSED
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        // The type only: a client error message can carry the request URL, and with it the account id.
        log.warnf("account-service gave no standing answer (%s)", ex.javaClass.simpleName)
        DebtorStanding.UNAVAILABLE
    }

    /** Null for an account that account-service does not know. That is an answer, so it must not open the breaker. */
    @ResilienceProfile(ResilienceProfiles.READ)
    @Timeout(ResilienceProfiles.Read.TIMEOUT_MS)
    @Retry(
        maxRetries = ResilienceProfiles.Read.MAX_RETRIES,
        delay = ResilienceProfiles.Read.DELAY_MS,
        jitter = ResilienceProfiles.Read.JITTER_MS,
        retryOn = [Exception::class],
    )
    @CircuitBreaker(
        requestVolumeThreshold = ResilienceProfiles.Read.CB_REQUEST_VOLUME_THRESHOLD,
        failureRatio = ResilienceProfiles.Read.CB_FAILURE_RATIO,
        delay = ResilienceProfiles.Read.CB_DELAY_MS,
        successThreshold = ResilienceProfiles.Read.CB_SUCCESS_THRESHOLD,
    )
    open suspend fun readWithResilience(accountId: UUID): AccountStandingResponse? = try {
        client.getById(accountId).awaitSuspending()
    } catch (ex: WebApplicationException) {
        if (ex.response.saysAccountNotFound()) null else throw ex
    }
}

private const val HTTP_NOT_FOUND = 404

/** The code account-service gives when it looked and holds no such account. */
private const val ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND"

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class AccountErrorResponse(val code: String? = null)

/**
 * A bare 404 can also come from a wrong route or a proxy. Only the code proves that account-service
 * looked; an unreadable body proves nothing.
 */
private fun Response.saysAccountNotFound(): Boolean = status == HTTP_NOT_FOUND &&
    runCatching { readEntity(AccountErrorResponse::class.java)?.code }.getOrNull() == ACCOUNT_NOT_FOUND

private const val STATUS_ACTIVE = "ACTIVE"
private const val RESTRICTION_UNKNOWN = "ACCOUNT_RESTRICTION_UNKNOWN"

/**
 * ALLOWED needs the requested account, ACTIVE, with an explicit `mayDebit = true`. A known status
 * other than ACTIVE is a refusal, whatever the rest of the answer says. A `false` that
 * account-service gives only because its restriction data is not current is not a finding about
 * the customer, so it is UNAVAILABLE and asked again.
 */
internal fun AccountStandingResponse.toDebtorStanding(requested: UUID): DebtorStanding {
    val mayDebit = standing?.mayDebit
    return when {
        id != requested || mayDebit == null -> DebtorStanding.UNAVAILABLE
        status == null -> DebtorStanding.UNAVAILABLE
        status != STATUS_ACTIVE -> DebtorStanding.REFUSED
        mayDebit -> DebtorStanding.ALLOWED
        standing?.restrictionReason == RESTRICTION_UNKNOWN -> DebtorStanding.UNAVAILABLE
        else -> DebtorStanding.REFUSED
    }
}
