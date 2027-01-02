// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.port.`in`

import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.domain.model.ConsentStatusOb
import com.openbank.psd2.domain.model.ObAccount
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.ObBalance
import com.openbank.psd2.domain.model.ObConsentRequest
import com.openbank.psd2.domain.model.ObConsentResponse
import com.openbank.psd2.domain.model.ObTransaction
import com.openbank.psd2.domain.model.PaymentInitiationResponse
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import java.time.LocalDate
import java.util.UUID

/**
 * `psuPresent`: the TPP states that the PSU is asking right now (Berlin Group `PSU-IP-Address`). Such an
 * access is recorded but does not use up the four a day of RTS (EU) 2018/389 Art. 36(5)(b).
 */
data class GetAccountsQuery(val consentId: String, val tppId: String, val psuPresent: Boolean = false)
data class GetBalancesQuery(
    val consentId: String,
    val tppId: String,
    val accountId: String,
    val psuPresent: Boolean = false,
)
data class GetTransactionsQuery(
    val consentId: String,
    val tppId: String,
    val accountId: String,
    val dateFrom: LocalDate?,
    val dateTo: LocalDate?,
    val bookingStatus: BookingStatus,
    val limit: Int = 50,
    val afterCursor: String? = null,
    val psuPresent: Boolean = false,
)

data class CreateConsentCommand(
    val tppId: String,
    val tppName: String,
    val request: ObConsentRequest,
    val redirectUri: String?,
    /** `X-Request-ID`: a retry with the same one creates no second consent. */
    val requestId: String,
)

/** A card issuer asks for a consent to confirm funds on one account (PSD2 Art. 65). */
data class CreateFundsConsentCommand(
    val tppId: String,
    val tppName: String,
    val iban: String,
    val redirectUri: String?,
    val requestId: String,
)

data class ConfirmFundsQuery(val consentId: String, val tppId: String, val iban: String, val amount: ObAmount)

/** Which endpoints manage a consent. Each kind is unknown at the endpoints of the other. */
enum class ConsentKind(val scopes: Set<String>) {
    ACCOUNT_INFORMATION(
        setOf("ACCOUNTS_READ", "BALANCES_READ", "TRANSACTIONS_READ", "STANDING_ORDERS_READ", "DIRECT_DEBITS_READ"),
    ),
    FUNDS_CONFIRMATION(setOf("FUNDS_CONFIRMATION")),
}

data class GetConsentQuery(
    val consentId: String,
    val tppId: String,
    val kind: ConsentKind = ConsentKind.ACCOUNT_INFORMATION,
)
data class DeleteConsentCommand(
    val consentId: String,
    val tppId: String,
    val kind: ConsentKind = ConsentKind.ACCOUNT_INFORMATION,
)
data class AuthorisationQuery(
    val consentId: String,
    val authorisationId: String,
    val tppId: String,
    val kind: ConsentKind = ConsentKind.ACCOUNT_INFORMATION,
)

/** Berlin Group `scaStatus`, reduced to what a decoupled approval can report. */
enum class ScaStatusOb(val wire: String) { STARTED("started"), FINALISED("finalised"), FAILED("failed") }

data class ConsentAuthorisation(val authorisationId: UUID, val scaStatus: ScaStatusOb)

data class InitiatePaymentCommand(
    val tppId: String,
    /** Optional: the PSU approves each payment by itself. One that is named must allow the payment. */
    val consentId: String?,
    val product: PaymentProduct,
    val payment: Any,
    val idempotencyKey: String,
)

data class GetPaymentStatusQuery(val paymentId: String, val tppId: String, val product: PaymentProduct)
data class PaymentAuthorisationQuery(
    val paymentId: String,
    val authorisationId: String,
    val tppId: String,
    val product: PaymentProduct,
)

interface AccountInformationUseCase {
    suspend fun getAccounts(query: GetAccountsQuery): List<ObAccount>
    suspend fun getBalances(query: GetBalancesQuery): AccountBalances
    suspend fun getTransactions(query: GetTransactionsQuery): TransactionPage
}

data class AccountBalances(val iban: String, val balances: List<ObBalance>)

data class TransactionPage(
    val iban: String,
    val booked: List<ObTransaction>,
    val pending: List<ObTransaction>,
    val nextCursor: String?,
)

interface ConsentManagementUseCase {
    suspend fun createConsent(command: CreateConsentCommand): ObConsentResponse
    suspend fun createFundsConsent(command: CreateFundsConsentCommand): ObConsentResponse
    suspend fun getConsent(query: GetConsentQuery): ObConsentResponse
    suspend fun deleteConsent(command: DeleteConsentCommand)
    suspend fun getConsentStatus(query: GetConsentQuery): ConsentStatusOb

    /** Asks the PSU again, for a consent whose earlier challenge ran out. */
    suspend fun startAuthorisation(query: GetConsentQuery): ConsentAuthorisation
    suspend fun getAuthorisation(query: AuthorisationQuery): ConsentAuthorisation
}

interface PaymentInitiationUseCase {
    suspend fun initiatePayment(command: InitiatePaymentCommand): PaymentInitiationResponse
    suspend fun getPaymentStatus(query: GetPaymentStatusQuery): PaymentStatus
    suspend fun getAuthorisation(query: PaymentAuthorisationQuery): ScaStatusOb

    /** Moves an unfinished payment on, without anyone asking for its status. */
    suspend fun advance(paymentId: UUID)
}

interface FundsConfirmationUseCase {
    /** Yes or no, and nothing else about the balance. */
    suspend fun fundsAvailable(query: ConfirmFundsQuery): Boolean
}
