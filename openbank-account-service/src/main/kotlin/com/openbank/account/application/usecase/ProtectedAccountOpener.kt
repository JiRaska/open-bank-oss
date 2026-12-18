// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.PartyDirectoryPort
import com.openbank.account.application.port.out.QualifyingOffering
import com.openbank.account.application.port.out.QualifyingOfferingPort
import com.openbank.account.application.port.out.QualifyingOfferings
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountErrorCode
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.money.CurrencyCode
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Opens the NEW protected account for an approved request and proves it is the right one. */
@ApplicationScoped
class ProtectedAccountOpener(
    private val accounts: AccountUseCase,
    private val stored: AccountRepository,
    private val parties: PartyDirectoryPort,
    private val offerings: QualifyingOfferingPort,
    private val clock: Clock,
) {
    /**
     * Open the NEW account and prove it is the one this request asked for. The idempotency key is
     * global, so a replay could hand back an account some other caller opened under the same key:
     * the key is bound to a fingerprint of (request, debtor, product) — a reused key with another
     * fingerprint is refused by the opening use case — and the returned account must belong to the
     * debtor and carry the resolved offering, or nothing is recorded.
     *
     * The offering is resolved through the v2 catalog by capability and market (ADR-0405 D6), its
     * published revision is pinned on the opening, and the currency is the revision's own.
     *
     * An account this request already opened is returned before the catalog or the directory is
     * asked: a process that died before recording it must be able to finish within the statutory
     * deadline whatever the catalog offers now, on the account and pin it already has.
     */
    suspend fun openVerified(request: ProtectedAccountRequest, checker: String): UUID {
        alreadyOpened(request)?.let { return it }
        val offering = resolveOffering(request.id)
        val product = offering.revision.offeringId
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
                idempotencyKey = openingKey(request),
                requestHash = fingerprint(request, product),
                partyId = request.partyId,
                productId = product,
                accountType = AccountType.CURRENT,
                currency = CurrencyCode.of(offering.currency),
                requestedBy = UUID.nameUUIDFromBytes(checker.toByteArray()),
                // Screening runs on the directory's name, never on the name keyed into the request.
                legalName = directory.legalName,
                pinnedRevision = ProductRevisionPin(
                    offeringId = product,
                    productCode = offering.offeringCode,
                    revisionId = offering.revision.revisionId,
                    revisionNumber = offering.revision.number,
                    contentHash = offering.revision.contentHash,
                    irRevisionHash = offering.revision.irRevisionHash,
                    irVersion = offering.revision.irVersion,
                    pinnedAt = clock.instant(),
                ),
            ),
        )
        if (account.partyId != request.partyId || account.productId != product) {
            throw OpenedAccountMismatchException(request.id)
        }
        return account.id
    }

    /**
     * The account an interrupted approval of this request opened, or null. The key alone proves
     * nothing: the account must be the debtor's, and the stored fingerprint must be the one this
     * request writes for that account's own product. A missing fingerprint is a mismatch.
     */
    private suspend fun alreadyOpened(request: ProtectedAccountRequest): UUID? {
        val key = openingKey(request)
        val account = stored.findByIdempotencyKey(key) ?: return null
        if (account.partyId != request.partyId ||
            stored.findIdempotencyRequestHash(key) != fingerprint(request, account.productId)
        ) {
            throw OpenedAccountMismatchException(request.id)
        }
        return account.id
    }

    private fun openingKey(request: ProtectedAccountRequest) = "$PROTECTED_ACCOUNT_KEY_PREFIX${request.id}"

    private fun fingerprint(request: ProtectedAccountRequest, product: UUID) =
        AuditChain.sha256Hex("protected-account:${request.id}:${request.partyId}:$product")

    /** Exactly one published offering must qualify; zero, several or no answer open nothing. */
    private suspend fun resolveOffering(requestId: UUID): QualifyingOffering =
        when (val answer = offerings.qualifying(PROTECTED_ACCOUNT_CAPABILITY, JURISDICTION, clock.instant())) {
            QualifyingOfferings.Unavailable -> throw ProtectedAccountProductUnavailableException(requestId)
            is QualifyingOfferings.Answered -> answer.offerings.singleOrNull()
                ?: throw ProtectedAccountProductAmbiguousException(requestId, answer.offerings.map { it.offeringCode })
        }

    companion object {
        /** The catalog capability a §304c product declares (ADR-0405 D1). */
        const val PROTECTED_ACCOUNT_CAPABILITY = "legal.protected-account"

        /**
         * §304c is Czech law, so the product is looked up in the Czech market. The request carries
         * no jurisdiction of its own; this names the statute's, not a currency (ADR-0405 D6).
         */
        const val JURISDICTION = "CZ"
    }
}

/**
 * Idempotency-key namespace owned by protected-account openings. The public open-account endpoint
 * refuses keys in it, so no external caller can pre-occupy the key a request will open under.
 */
const val PROTECTED_ACCOUNT_KEY_PREFIX = "protected-account:"

/** The debtor cannot be verified against the party directory; nothing is opened. */
class DebtorIneligibleException(id: UUID, why: String) : IllegalStateException("protected-account request $id: $why")

/** product-catalog could not say which offering qualifies: nothing opens, retry later (503). */
class ProtectedAccountProductUnavailableException(id: UUID) :
    Unavailable(
        clientMessage = "The product catalog is temporarily unavailable; retry later",
        retryAfter = CATALOG_RETRY_AFTER,
        errorCode = ProtectedAccountErrorCode.PRODUCT_CATALOG_UNAVAILABLE,
        internalDetail =
        "protected-account request $id: product-catalog could not resolve the protected-account offering",
    )

/**
 * Zero or several published offerings qualify, so none can be chosen: nothing opens (ADR-0405 D6).
 * Zero is the state until a human publishes the CZ revision; several is a catalog misconfiguration.
 */
class ProtectedAccountProductAmbiguousException(id: UUID, candidates: List<String>) :
    Conflict(
        clientMessage = "Exactly one published protected-account offering is required",
        errorCode = ProtectedAccountErrorCode.PROTECTED_ACCOUNT_PRODUCT_NOT_UNIQUE,
        internalDetail = "protected-account request $id: ${candidates.size} published offerings qualify " +
            "(${candidates.joinToString()}); exactly one is required",
    )

private const val CATALOG_RETRY_AFTER_SECONDS = 30L
private val CATALOG_RETRY_AFTER: Duration = Duration.ofSeconds(CATALOG_RETRY_AFTER_SECONDS)

/** The opening use case returned an account that is not this debtor's protected-account product. */
class OpenedAccountMismatchException(id: UUID) :
    IllegalStateException("protected-account request $id: the opened account does not belong to this request")

private fun normalise(name: String): String = name.trim().replace(Regex("\\s+"), " ").lowercase()
