// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.clients.account.AccountClient
import com.openbank.clients.account.AccountLookup
import com.openbank.clients.account.api.AccountsApi
import com.openbank.clients.account.model.AccountBalanceResponse
import com.openbank.clients.account.model.AccountResponse
import com.openbank.clients.account.model.AccountStanding
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.ObBalance
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * account-service, GENERATED from its own `openapi.yaml` (`openbank-client-account`, ADR-0319). Never
 * called directly: [AccountClient] is the only place that interprets the raw responses.
 *
 * The bearer comes from the NAMED oidc-client `m2m`: Keycloak client `openbank-psd2`, ROLE_API only,
 * granted `account.read` by identity in `account_rest_ext.rego`.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
interface AccountServiceRestClient : AccountsApi

private const val TIMEOUT_MS = 3000L

/** The guarded calls: reads only, so a retry can repeat nothing but the question. No fallbacks. */
@ApplicationScoped
@ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Account lookups and balances share a 3 s read timeout")
class AccountServiceGateway(@RestClient rest: AccountServiceRestClient) {
    private val client = AccountClient(rest)

    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(TIMEOUT_MS)
    suspend fun byIban(iban: String): AccountLookup = client.getAccountByIban(iban).awaitSuspending()

    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(TIMEOUT_MS)
    suspend fun byId(accountId: UUID): AccountLookup = client.getAccount(accountId).awaitSuspending()

    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(TIMEOUT_MS)
    suspend fun balance(accountId: UUID): AccountBalanceResponse = client.getAccountBalance(accountId).awaitSuspending()
}

@ApplicationScoped
class RestAccountServiceClient(private val gateway: AccountServiceGateway) : AccountServiceClient {

    override suspend fun findByIban(iban: String): LinkedAccount? =
        authoritative(UPSTREAM) { gateway.byIban(iban).toLinkedAccount() }

    override suspend fun findById(accountId: UUID): LinkedAccount? =
        authoritative(UPSTREAM) { gateway.byId(accountId).toLinkedAccount() }

    override suspend fun getBalances(accountId: UUID): List<ObBalance> = authoritative(UPSTREAM) {
        val balance = gateway.balance(accountId)
        val currency = requireNotNull(balance.currencyCode) { "balance without a currency" }
        val changedAt = balance.lastUpdatedAt
        listOf(
            "interimBooked" to requireNotNull(balance.currentBalance) { "balance without a booked amount" },
            "interimAvailable" to requireNotNull(balance.availableBalance) { "balance without an available amount" },
        ).map { (type, amount) ->
            ObBalance(ObAmount(currency, amount), type, lastChangeDateTime = changedAt, referenceDate = null)
        }
    }

    private fun AccountLookup.toLinkedAccount(): LinkedAccount? = when (this) {
        AccountLookup.NotFound -> null
        is AccountLookup.Found -> LinkedAccount(
            id = requireNotNull(account.id) { "account without an id" },
            iban = requireNotNull(account.accountNumber) { "account without an IBAN" },
            partyId = requireNotNull(account.partyId) { "account without an owner" }.toString(),
            currency = requireNotNull(account.currencyCode) { "account without a currency" },
            accountType = account.accountType,
            nickname = account.nickname,
            // Dormant and frozen accounts still belong to the PSU, who can still see them. A closed or
            // never activated one is not an accessible payment account.
            open = account.status in OPEN_STATUSES,
            debitable = account.mayPay(),
        )
    }

    /** The bank's own standing decides: an ACTIVE account can still be restricted. Unknown is not a yes. */
    private fun AccountResponse.mayPay(): Boolean? {
        val standing = standing
        return when {
            status != null && status != AccountResponse.Status.ACTIVE -> false
            standing?.restrictionReason == NOT_ESTABLISHED -> null
            else -> standing?.mayDebit
        }
    }

    private companion object {
        const val UPSTREAM = "account-service"
        val NOT_ESTABLISHED = AccountStanding.RestrictionReason.ACCOUNT_RESTRICTION_UNKNOWN
        val OPEN_STATUSES = setOf(
            AccountResponse.Status.ACTIVE,
            AccountResponse.Status.DORMANT,
            AccountResponse.Status.FROZEN,
        )
    }
}
