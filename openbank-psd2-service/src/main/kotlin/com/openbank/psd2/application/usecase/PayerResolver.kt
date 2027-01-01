// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.PayerDirectory
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.Payer
import jakarta.enterprise.context.ApplicationScoped

/**
 * Who pays from an account, as the bank's own records state it (#15016). The payment rails do not repeat
 * these checks for psd2-service, so they are made here, before the PSU is asked and again before sending.
 */
@ApplicationScoped
class PayerResolver(private val accounts: AccountServiceClient, private val payers: PayerDirectory) {

    /**
     * `null` unless the account may be debited now and its owner is an active individual. The owner is the
     * one asked to approve, so nobody pays on delegated authority; a business may need several signatures
     * and has no payer here.
     */
    suspend fun payerOf(iban: String): Payer? {
        val account = accounts.findByIban(iban) ?: return null
        if (!(account.debitable ?: throw UpstreamUnavailableException("account-service"))) return null
        val name = payers.nameOf(account.partyId) ?: return null
        return Payer(account.id, account.partyId, name)
    }

    /** Whether the payer the PSU approved for can still pay; a changed name does not matter. */
    suspend fun stillPays(payer: Payer, iban: String): Boolean {
        val now = payerOf(iban)
        return now != null && now.accountId == payer.accountId && now.partyId == payer.partyId
    }
}
