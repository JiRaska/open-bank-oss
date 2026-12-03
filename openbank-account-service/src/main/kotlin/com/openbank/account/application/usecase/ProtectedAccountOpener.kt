// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.out.PartyDirectoryPort
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.domain.money.CurrencyCode
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/** Opens the NEW protected account for an approved request and proves it is the right one. */
@ApplicationScoped
class ProtectedAccountOpener(
    private val accounts: AccountUseCase,
    private val parties: PartyDirectoryPort,
    @ConfigProperty(name = "openbank.protected-account.product-id")
    private val productId: Optional<String>,
) {
    /**
     * Open the NEW account and prove it is the one this request asked for. The idempotency key is
     * global, so a replay could hand back an account some other caller opened under the same key:
     * the key is bound to a fingerprint of (request, debtor, product) — a reused key with another
     * fingerprint is refused by the opening use case — and the returned account must belong to the
     * debtor and carry the configured product, or nothing is recorded.
     */
    suspend fun openVerified(request: ProtectedAccountRequest, checker: String): UUID {
        val product = productId.map(UUID::fromString).orElseThrow {
            IllegalStateException("openbank.protected-account.product-id is not configured")
        }
        val directory = parties.find(request.partyId)
        val ineligibility = when {
            directory == null -> "debtor is not in the party directory"
            normalise(directory.legalName) != normalise(request.debtorLegalName) ->
                "debtor name does not match the party directory"
            else -> null
        }
        if (ineligibility != null || directory == null) {
            throw DebtorIneligibleException(request.id, ineligibility ?: "debtor is not in the party directory")
        }
        val account = accounts.openAccount(
            OpenAccountCommand(
                idempotencyKey = "$PROTECTED_ACCOUNT_KEY_PREFIX${request.id}",
                requestHash = AuditChain.sha256Hex("protected-account:${request.id}:${request.partyId}:$product"),
                partyId = request.partyId,
                productId = product,
                accountType = AccountType.CURRENT,
                currency = CurrencyCode.of(PROTECTED_ACCOUNT_CURRENCY),
                requestedBy = UUID.nameUUIDFromBytes(checker.toByteArray()),
                // Screening runs on the directory's name, never on the name keyed into the request.
                legalName = directory.legalName,
            ),
        )
        if (account.partyId != request.partyId || account.productId != product) {
            throw OpenedAccountMismatchException(request.id)
        }
        return account.id
    }

    private companion object {
        const val PROTECTED_ACCOUNT_CURRENCY = "CZK"
    }
}

/**
 * Idempotency-key namespace owned by protected-account openings. The public open-account endpoint
 * refuses keys in it, so no external caller can pre-occupy the key a request will open under.
 */
const val PROTECTED_ACCOUNT_KEY_PREFIX = "protected-account:"

/** The debtor cannot be verified against the party directory; nothing is opened. */
class DebtorIneligibleException(id: UUID, why: String) : IllegalStateException("protected-account request $id: $why")

/** The opening use case returned an account that is not this debtor's protected-account product. */
class OpenedAccountMismatchException(id: UUID) :
    IllegalStateException("protected-account request $id: the opened account does not belong to this request")

private fun normalise(name: String): String = name.trim().replace(Regex("\\s+"), " ").lowercase()
