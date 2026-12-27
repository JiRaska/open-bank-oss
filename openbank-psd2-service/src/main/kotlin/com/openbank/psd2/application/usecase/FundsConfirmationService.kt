// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.ConfirmFundsQuery
import com.openbank.psd2.application.port.`in`.FundsConfirmationUseCase
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.FundsCheck
import com.openbank.psd2.application.port.out.FundsCheckLedger
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

/** The scope of a consent to confirm funds. It allows no reading of the account. */
internal const val FUNDS_CONFIRMATION = "FUNDS_CONFIRMATION"

/** Does the account cover the amount right now? (PSD2 Art. 65). Nothing is reserved. */
@ApplicationScoped
class FundsConfirmationService(
    private val accounts: AccountServiceClient,
    private val consents: ConsentServiceClient,
    private val checks: FundsCheckLedger,
    private val clock: Clock,
    private val switch: FundsConfirmationSwitch,
) : FundsConfirmationUseCase {

    @Suppress("ThrowsCount") // each refusal is a different answer to the TPP
    override suspend fun fundsAvailable(query: ConfirmFundsQuery): Boolean {
        switch.requireOn()
        if (query.amount.amount.signum() <= 0) throw Psd2RequestFormatException("The amount must be positive")
        val consent = consents.requireOwnConsent(query.consentId, query.tppId, clock)
        val account = accounts.findByIban(query.iban)
            ?.takeIf { it.open && it.partyId == consent.partyId && it.iban in consent.accountIbans }
            ?: throw refused()
        if (!consents.validateConsent(consent.consentId, consent.granteeId, FUNDS_CONFIRMATION, account.iban)) {
            throw refused()
        }
        if (query.amount.currency != account.currency) {
            throw Psd2RequestFormatException("The amount must be in the currency of the account")
        }

        // Recorded before the balance is read, and kept even if that fails.
        val check = FundsCheck(UUID.fromString(consent.consentId), consent.granteeId, query.amount.amount)
        val question = checks.ask(check) ?: throw AccessExceededException()
        val covered = covers(account, query.amount.amount)
        if (!checks.answer(question, check, covered)) throw AccessExceededException()
        return covered
    }

    private suspend fun covers(account: LinkedAccount, amount: BigDecimal): Boolean {
        // The money of an account that cannot be debited is not available, whatever its balance.
        if (!(account.debitable ?: throw UpstreamUnavailableException("account-service"))) return false

        val available = accounts.getBalances(account.id)
            .singleOrNull { it.balanceType == "interimAvailable" && it.balanceAmount.currency == account.currency }
            ?: throw UpstreamUnavailableException("account-service")
        return available.balanceAmount.amount >= amount
    }

    private fun refused() = ConsentUnauthorizedException("The consent does not allow $FUNDS_CONFIRMATION")
}
