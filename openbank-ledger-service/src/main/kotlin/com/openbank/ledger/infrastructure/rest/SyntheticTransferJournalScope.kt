// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ForbiddenException
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.math.BigDecimal
import java.util.Optional
import java.util.UUID

/**
 * Bounds the opt-in Transaction relay to the configured two-account canary journal.
 * Other authorized synthetic writers and ordinary Transaction bookings do not use this fence.
 */
@ApplicationScoped
class SyntheticTransferJournalScope(
    @ConfigProperty(name = "openbank.synthetic-transfer.relay-enabled", defaultValue = "false")
    private val relayEnabled: Boolean,
    @ConfigProperty(name = "openbank.synthetic-transfer.source-account-id")
    sourceAccountId: Optional<UUID>,
    @ConfigProperty(name = "openbank.synthetic-transfer.target-account-id")
    targetAccountId: Optional<UUID>,
) {
    private val accounts = setOfNotNull(sourceAccountId.orElse(null), targetAccountId.orElse(null))

    private fun matchesPair(debit: UUID?, credit: UUID?): Boolean =
        accounts.size == 2 && UUID(0, 0) !in accounts && setOf(debit, credit) == accounts

    fun requireRelayedJournal(caller: SecurityIdentity, request: PostJournalRequest?) {
        if (ServiceAccountIdentity.verifiedClientId(caller) != TRANSACTION_CLIENT_ID) return
        if (!relayEnabled) throw ForbiddenException("Synthetic Transaction relay is disabled")
        val lines = requireNotNull(request) { "a request body is required" }.requireLines()
        if (!matchesFixture(lines)) {
            throw ForbiddenException("Synthetic journal is outside the configured transfer fixture")
        }
    }

    private fun matchesFixture(lines: List<PostJournalLineRequest>): Boolean {
        if (lines.size != 2) return false
        val debit = lines.singleOrNull { it.side == "DEBIT" } ?: return false
        val credit = lines.singleOrNull { it.side == "CREDIT" } ?: return false
        return matchesPair(debit.subAccountId, credit.subAccountId) &&
            debit.fixtureAmount() &&
            credit.fixtureAmount()
    }

    private fun PostJournalLineRequest.fixtureAmount(): Boolean =
        isFixtureAmount(amount, currencyCode, baseAmount, baseCurrencyCode)

    companion object {
        private const val TRANSACTION_CLIENT_ID = "openbank-transaction"
        private val FIXTURE_AMOUNT = BigDecimal("0.01")

        fun isFixtureAmount(
            native: BigDecimal,
            nativeCurrency: String,
            base: BigDecimal,
            baseCurrency: String,
        ): Boolean = nativeCurrency == "CZK" &&
            baseCurrency == "CZK" &&
            native.compareTo(FIXTURE_AMOUNT) == 0 &&
            base.compareTo(FIXTURE_AMOUNT) == 0
    }
}
