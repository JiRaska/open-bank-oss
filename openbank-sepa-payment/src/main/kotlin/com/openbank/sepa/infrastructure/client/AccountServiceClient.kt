// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountLookupPort
import com.openbank.sepa.application.port.out.AccountOwnerLookup
import com.openbank.sepa.application.port.out.AccountOwnerPort
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AccountStandingPort
import io.quarkus.oidc.client.OidcClient
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

@Path("/api/v1/accounts")
@Produces(MediaType.APPLICATION_JSON)
interface AccountServiceRestClient {
    @GET
    @Path("/{accountId}")
    fun getById(
        @HeaderParam("Authorization") authorization: String,
        @PathParam("accountId") accountId: String,
    ): io.smallrye.mutiny.Uni<AccountDto>
}

data class AccountDto(
    val id: String,
    val partyId: String,
    val status: String? = null,
    val standing: AccountStandingDto? = null,
)

data class AccountErrorDto(val code: String? = null)

/** The part of account-service's `AccountStandingResponse` this rail decides on. */
data class AccountStandingDto(val mayDebit: Boolean? = null, val restrictionReason: String? = null)

/** account-service answers `mayDebit=false` with this when it could not establish the standing. */
private const val STANDING_NOT_ESTABLISHED = "ACCOUNT_RESTRICTION_UNKNOWN"

private const val ACTIVE = "ACTIVE"
private const val ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND"

/**
 * What an answer says about the requested account (ADR-0374 D4). A status other than ACTIVE is a refusal,
 * whether or not its restrictions could be read. Otherwise only an explicit `mayDebit` counts, and a `false`
 * that says the standing could not be established is no answer: the payment waits, it is not refused.
 */
fun AccountDto.toStandingLookup(accountId: UUID): AccountStandingLookup {
    val mayDebit = standing?.mayDebit
    return when {
        id != accountId.toString() -> AccountStandingLookup.Unavailable(UnavailableCause.MISSING_DATA)
        status != null && status != ACTIVE -> AccountStandingLookup.Known(mayDebit = false)
        mayDebit == null || standing?.restrictionReason == STANDING_NOT_ESTABLISHED ->
            AccountStandingLookup.Unavailable(UnavailableCause.MISSING_DATA)
        else -> AccountStandingLookup.Known(mayDebit)
    }
}

/**
 * A bare 404 can also come from a wrong route or a gateway. Only the code proves that account-service
 * looked; an unreadable body proves nothing.
 */
internal fun Response.saysAccountNotFound(): Boolean = status == HTTP_NOT_FOUND &&
    runCatching { readEntity(AccountErrorDto::class.java)?.code }.getOrNull() == ACCOUNT_NOT_FOUND

private sealed interface AccountRead {
    data class Found(val account: AccountDto) : AccountRead
    data object NoSuchAccount : AccountRead
    data object Failed : AccountRead
}

private const val HTTP_NOT_FOUND = 404

/**
 * The SEPA rail's port of the domestic rail's `AccountServiceClient` (#3274 → #8505). Built
 * through [org.eclipse.microprofile.rest.client.RestClientBuilder] rather than `@RestClient`
 * because the M2M token is fetched per call from the [OidcClient], not injected as a header
 * provider. A failed lookup returns null — the caller still opens the AML case (losing a case
 * over a resolution outage is worse than an imprecise one) but logs it loudly.
 */
@ApplicationScoped
class AccountServiceClient(
    private val oidcClient: Instance<OidcClient>,
    @ConfigProperty(
        name = "quarkus.rest-client.account-service.url",
        defaultValue = "http://account-service.accounts.svc:8100",
    )
    private val baseUrl: String,
) : AccountLookupPort,
    AccountStandingPort,
    AccountOwnerPort {

    private val log = Logger.getLogger(AccountServiceClient::class.java)

    private val httpClient by lazy {
        org.eclipse.microprofile.rest.client.RestClientBuilder.newBuilder()
            .baseUri(java.net.URI.create(baseUrl))
            .build(AccountServiceRestClient::class.java)
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun findPartyByAccountId(accountId: UUID): UUID? = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        val dto = httpClient.getById("Bearer $token", accountId.toString()).awaitSuspending()
        UUID.fromString(dto.partyId)
    } catch (ex: CancellationException) {
        // A cancelled lookup is not an unresolved party: null would open the case with the account id.
        throw ex
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        if (ex.response.status != HTTP_NOT_FOUND) {
            log.warnf(ex, "Party lookup for account %s failed with HTTP %d", accountId, ex.response.status)
        }
        null
    } catch (ex: Exception) {
        log.warnf(ex, "Party lookup for account %s failed", accountId)
        null
    }

    /** Every way of not getting a usable answer is Unavailable, never "may debit". */
    override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup = when (val read = read(accountId)) {
        is AccountRead.Found -> read.account.toStandingLookup(accountId)
        AccountRead.NoSuchAccount -> AccountStandingLookup.Known(mayDebit = false)
        AccountRead.Failed -> AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)
    }

    override suspend fun ownerOf(accountId: UUID): AccountOwnerLookup = when (val read = read(accountId)) {
        is AccountRead.Found ->
            read.account.takeIf { it.id == accountId.toString() }
                ?.let { account -> runCatching { UUID.fromString(account.partyId) }.getOrNull() }
                ?.let(AccountOwnerLookup::Found)
                ?: AccountOwnerLookup.Unavailable
        AccountRead.NoSuchAccount -> AccountOwnerLookup.NoSuchAccount
        AccountRead.Failed -> AccountOwnerLookup.Unavailable
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun read(accountId: UUID): AccountRead = try {
        val token = oidcClient.get().tokens.awaitSuspending().accessToken
        AccountRead.Found(httpClient.getById("Bearer $token", accountId.toString()).awaitSuspending())
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: jakarta.ws.rs.WebApplicationException) {
        log.warnf("Debtor account read failed with HTTP %d", ex.response.status)
        if (ex.response.saysAccountNotFound()) AccountRead.NoSuchAccount else AccountRead.Failed
    } catch (ex: Exception) {
        log.warnf("Debtor account read failed (%s)", ex.javaClass.simpleName)
        AccountRead.Failed
    }
}
