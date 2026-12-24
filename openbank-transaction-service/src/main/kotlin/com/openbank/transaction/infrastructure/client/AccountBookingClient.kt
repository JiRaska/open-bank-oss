// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.transaction.infrastructure.client

import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.market.BookingContext
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.transaction.application.port.out.AccountBookingPort
import com.openbank.transaction.domain.model.TransactionBookingErrorCode
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/accounts")
interface AccountBookingClient {
    @GET
    @Path("/{accountId}")
    fun read(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(SyntheticTaint.KAFKA_HEADER) taint: String?,
    ): Uni<AccountBookingView>
}

data class AccountStandingBookingView(val mayCredit: Boolean? = null)

data class AccountBookingView(
    val id: UUID,
    val bookingContext: BookingContext? = null,
    val currencyCode: String? = null,
    val standing: AccountStandingBookingView? = null,
    val partyId: UUID? = null,
)

@ApplicationScoped
class AccountBookingAdapter(@RestClient private val client: AccountBookingClient) : AccountBookingPort {
    override suspend fun context(accountId: UUID, synthetic: Boolean, currency: CurrencyCode): BookingContext? {
        val account = read(accountId, synthetic)
        check(account.id == accountId) { "Account booking response is bound to a different account" }
        require(account.bookingContext?.mode != "BRANCH" || account.currencyCode == currency.code) {
            "Branch account currency is unknown or differs from payment currency"
        }
        return account.bookingContext
    }

    override suspend fun ownerOf(accountId: UUID, synthetic: Boolean): UUID =
        readOrUnavailable(accountId, synthetic).partyId ?: throw Unavailable(
            clientMessage = "Account owner is temporarily unavailable",
            internalDetail = "Account $accountId answered without partyId",
        )

    override suspend fun requireTargetCreditable(accountId: UUID, synthetic: Boolean) {
        val account = readOrUnavailable(accountId, synthetic)
        when (account.standing?.mayCredit) {
            true -> Unit
            false -> throw RuleViolation(
                clientMessage = "The target account cannot receive a credit",
                errorCode = TransactionBookingErrorCode.TARGET_ACCOUNT_NOT_CREDITABLE,
            )
            null -> throw Unavailable(
                clientMessage = "Account standing is temporarily unavailable",
                internalDetail = "Account $accountId answered without standing.mayCredit",
            )
        }
    }

    override suspend fun refuseKnownUncreditableTarget(accountId: UUID, synthetic: Boolean) {
        val account = try {
            read(accountId, synthetic)
        } catch (ex: CancellationException) {
            throw ex
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            // A branch refund keeps the committed route when current standing cannot be read.
            return
        }
        if (account.id != accountId) return
        if (account.standing?.mayCredit == false) {
            throw RuleViolation(
                clientMessage = "The target account cannot receive a credit",
                errorCode = TransactionBookingErrorCode.TARGET_ACCOUNT_NOT_CREDITABLE,
            )
        }
    }

    private suspend fun readOrUnavailable(accountId: UUID, synthetic: Boolean): AccountBookingView {
        val account = try {
            read(accountId, synthetic)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Unavailable) {
            throw ex
        } catch (@Suppress("TooGenericExceptionCaught") ex: Exception) {
            // Any failed account read is unavailability: a 404, a timeout and a broken body all
            // mean standing was not established, and a credit must not be booked on that.
            throw Unavailable(
                clientMessage = "Account standing is temporarily unavailable",
                internalDetail = "Account standing lookup failed for $accountId",
                cause = ex,
            )
        }
        check(account.id == accountId) { "Account booking response is bound to a different account" }
        return account
    }

    private suspend fun read(accountId: UUID, synthetic: Boolean): AccountBookingView =
        client.read(accountId, if (synthetic) SyntheticTaint.headerValue() else null).awaitSuspending()
}
