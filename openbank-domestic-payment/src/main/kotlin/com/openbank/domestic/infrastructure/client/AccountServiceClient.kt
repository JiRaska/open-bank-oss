// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.client

import com.openbank.domestic.application.port.out.AccountBalancePort
import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.libs.fincrime.admission.UnavailableCause
import io.quarkus.oidc.client.OidcClient
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

@Path("/api/v1/accounts")
@Produces(MediaType.APPLICATION_JSON)
interface AccountServiceRestClient {
    @GET
    @Path("/iban/{iban}")
    fun getByIban(
        @HeaderParam("Authorization") authorization: String,
        @PathParam("iban") iban: String,
    ): io.smallrye.mutiny.Uni<AccountDto>

    @GET
    @Path("/{accountId}")
    fun getById(
        @HeaderParam("Authorization") authorization: String,
        @PathParam("accountId") accountId: String,
    ): io.smallrye.mutiny.Uni<AccountDto>

    @GET
    @Path("/{accountId}/balance")
    fun getBalance(
        @HeaderParam("Authorization") authorization: String,
        @PathParam("accountId") accountId: UUID,
        @QueryParam("currency") currency: String,
    ): io.smallrye.mutiny.Uni<AccountBalanceDto>
}

data class AccountDto(
    val id: String,
    val partyId: String,
    val standing: AccountStandingDto? = null,
    val status: String? = null,
)

/** account-service's `AccountStandingResponse`; the rail reads whether the account may be debited. */
data class AccountStandingDto(
    val mayDebit: Boolean? = null,
    val mayCredit: Boolean? = null,
    val reason: String? = null,
    val restrictionReason: String? = null,
)

/** account-service answers `mayDebit: false` with this when it could not establish the standing. */
private const val STANDING_NOT_ESTABLISHED = "ACCOUNT_RESTRICTION_UNKNOWN"

private const val STATUS_ACTIVE = "ACTIVE"

data class AccountBalanceDto(
    val availableBalance: BigDecimal? = null,
    val accountId: UUID? = null,
    val currencyCode: String? = null,
)

private const val HTTP_NOT_FOUND = 404

/** The code account-service gives when it looked and holds no such account. */
private const val ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND"

data class AccountErrorDto(val code: String? = null)

/**
 * A bare 404 can also come from a wrong route, a gateway or an ownership refusal. Only the code proves that
 * account-service looked (#19345); an unreadable body proves nothing.
 */
private fun Response.saysAccountNotFound(): Boolean = status == HTTP_NOT_FOUND &&
    runCatching { readEntity(AccountErrorDto::class.java)?.code }.getOrNull() == ACCOUNT_NOT_FOUND

/**
 * What an account lookup says about standing (ADR-0374 D4). A response about another account, with no
 * `standing`, or with no `mayDebit`, is NOT "may debit": it is an answer the rail cannot use. Nor is a `false`
 * that says a restriction could not be established: the payment waits, it is not refused. An account whose
 * status is known and not ACTIVE may not be debited whatever is unknown about its restrictions.
 */
fun AccountDto.toStandingLookup(accountId: UUID): AccountStandingLookup {
    if (id != accountId.toString()) return AccountStandingLookup.Unavailable(UnavailableCause.MISSING_DATA)
    val owner = UUID.fromString(partyId)
    val established = standing?.takeUnless { it.restrictionReason == STANDING_NOT_ESTABLISHED }
    if (status != null && status != STATUS_ACTIVE) {
        return AccountStandingLookup.Known(owner, mayDebit = false, established?.reason ?: "ACCOUNT_$status")
    }
    val mayDebit = established?.mayDebit ?: return AccountStandingLookup.Unavailable(UnavailableCause.MISSING_DATA)
    return AccountStandingLookup.Known(owner, mayDebit, established.reason)
}

@ApplicationScoped
class AccountServiceClient(
    private val oidcClient: Instance<OidcClient>,
    @ConfigProperty(
        name = "quarkus.rest-client.account-service.url",
        defaultValue = "http://account-service.accounts.svc:8100",
    )
    private val baseUrl: String,
    // The builder below does not read these keys by itself; without them a read may take 30 seconds.
    @ConfigProperty(name = "quarkus.rest-client.account-service.connect-timeout", defaultValue = "2000")
    private val connectTimeoutMs: Long,
    @ConfigProperty(name = "quarkus.rest-client.account-service.read-timeout", defaultValue = "5000")
    private val readTimeoutMs: Long,
) : AccountLookupPort,
    AccountStandingPort,
    AccountBalancePort {

    private val log = Logger.getLogger(AccountServiceClient::class.java)

    private val httpClient by lazy {
        org.eclipse.microprofile.rest.client.RestClientBuilder.newBuilder()
            .baseUri(java.net.URI.create(baseUrl))
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build(AccountServiceRestClient::class.java)
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun findPartyByIban(iban: String): UUID? = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        val dto = httpClient.getByIban("Bearer $token", iban).awaitSuspending()
        UUID.fromString(dto.partyId)
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        if (ex.response.status == HTTP_NOT_FOUND) {
            null
        } else {
            log.warnf("Account lookup failed with HTTP %d — treating as external", ex.response.status)
            null
        }
    } catch (ex: Exception) {
        log.warnf("Account lookup failed (%s) — treating as external", ex.javaClass.simpleName)
        null
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun findPartyByAccountId(accountId: UUID): UUID? = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        val dto = httpClient.getById("Bearer $token", accountId.toString()).awaitSuspending()
        UUID.fromString(dto.partyId)
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        if (ex.response.status != HTTP_NOT_FOUND) {
            log.warnf("Party lookup failed with HTTP %d", ex.response.status)
        }
        null
    } catch (ex: Exception) {
        log.warnf("Party lookup failed (%s)", ex.javaClass.simpleName)
        null
    }

    /**
     * Standing, read with the account (ADR-0374 D4). Every way of not getting a usable answer is
     * [AccountStandingLookup.Unavailable], never "may debit": a 404 without account-service's code, a response
     * without `standing` (an account-service older than the field) and a failed call alike.
     */
    @Suppress("TooGenericExceptionCaught")
    override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        httpClient.getById("Bearer $token", accountId.toString()).awaitSuspending().toStandingLookup(accountId).also {
            if (it is AccountStandingLookup.Unavailable) {
                log.warnf("Account lookup gave no usable standing — treating standing as unavailable")
            }
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        if (ex.response.saysAccountNotFound()) {
            AccountStandingLookup.NoSuchAccount
        } else {
            log.warnf("Standing lookup failed with HTTP %d", ex.response.status)
            AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)
        }
    } catch (ex: Exception) {
        log.warnf("Standing lookup failed (%s)", ex.javaClass.simpleName)
        AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun availableBalance(accountId: UUID, currency: String): BigDecimal? = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        val dto = httpClient.getBalance("Bearer $token", accountId, currency).awaitSuspending()
        dto.availableBalance
            ?.takeIf { dto.accountId == accountId && dto.currencyCode == currency }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        log.warnf("Balance lookup failed (%s)", ex.javaClass.simpleName)
        null
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun findAccountIdByIban(iban: String): AccountIdLookup = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        val dto = httpClient.getByIban("Bearer $token", iban).awaitSuspending()
        AccountIdLookup.Found(UUID.fromString(dto.id), dto.standing?.mayCredit)
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        if (ex.response.saysAccountNotFound()) {
            AccountIdLookup.NotFound
        } else {
            log.warnf("Account id lookup failed with HTTP %d", ex.response.status)
            AccountIdLookup.Unavailable
        }
    } catch (ex: Exception) {
        log.warnf("Account id lookup failed (%s)", ex.javaClass.simpleName)
        AccountIdLookup.Unavailable
    }
}
