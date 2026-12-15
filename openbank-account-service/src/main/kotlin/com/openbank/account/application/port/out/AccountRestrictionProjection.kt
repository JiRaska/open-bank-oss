// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.restriction.RevisionOutcome
import java.util.UUID

interface AccountRestrictionProjection {
    /** Applies a snapshot and advances the stream watermark atomically, unless it conflicts. */
    suspend fun project(incoming: AccountRestriction): RevisionOutcome

    suspend fun findById(restrictionId: UUID): AccountRestriction?

    /** Includes tombstones and pocket terms; the reader decides which affect account standing. */
    suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction>

    /** Reads one account page in a single query; every requested account has a map entry. */
    suspend fun findForAccounts(accounts: List<Pair<UUID, UUID>>): Map<UUID, List<AccountRestriction>>

    suspend fun watermark(): AccountRestrictionWatermark?
}
