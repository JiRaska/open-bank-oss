// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import java.util.UUID

/** What account-service says about the account behind an IBAN, or that it could not be asked (#19345). */
sealed interface AccountIdLookup {
    /**
     * [mayCredit] is account-service's published standing. Null means the answer did not say,
     * which is not permission to credit and not a refusal either (#19363).
     */
    data class Found(val accountId: UUID, val mayCredit: Boolean? = null) : AccountIdLookup

    /** account-service answered 404 `ACCOUNT_NOT_FOUND`: it holds no account with this IBAN. */
    data object NotFound : AccountIdLookup

    /** No usable answer (any other 404 or HTTP error, a transport failure, a malformed body): nothing is known. */
    data object Unavailable : AccountIdLookup
}

interface AccountLookupPort {
    /** Returns the partyId that owns [iban], or null if not an internal account. */
    suspend fun findPartyByIban(iban: String): UUID?

    /**
     * Returns the partyId that OWNS [accountId], or null when it cannot be resolved.
     *
     * ADR-0032's documented follow-up. A payment carries only `debtorAccountId`, and the AML
     * adapter filled the case's required `partyId` with it — so every case opened from the payment
     * path pointed at a party that does not exist, and no join from `aml_cases.party_id` to the
     * party register resolved. `party_id` is `not null`, so the column looked populated and
     * healthy the whole time (#3274).
     */
    suspend fun findPartyByAccountId(accountId: UUID): UUID?

    /** Resolves [iban] to the id of the account in this bank that carries it. */
    suspend fun findAccountIdByIban(iban: String): AccountIdLookup
}
