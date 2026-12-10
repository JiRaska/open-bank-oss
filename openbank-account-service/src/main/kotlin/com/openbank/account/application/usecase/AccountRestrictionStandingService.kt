// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.domain.model.AccountStanding
import com.openbank.account.domain.model.StandingReason
import com.openbank.account.domain.model.restriction.AccountRestrictionStanding
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionScope
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** ADR-0397 D2 read model only: no freeze transition, notification, balance or posting effect. */
@ApplicationScoped
class AccountRestrictionStandingService(
    private val projection: AccountRestrictionProjection,
    private val coverage: AccountRestrictionCoverage,
    private val clock: Clock,
) {
    suspend fun standing(accountId: UUID, partyId: UUID, freshness: Duration): AccountRestrictionStanding =
        standings(listOf(accountId to partyId), freshness).getValue(accountId)

    @Suppress("TooGenericExceptionCaught")
    suspend fun standings(
        accounts: List<Pair<UUID, UUID>>,
        freshness: Duration,
    ): Map<UUID, AccountRestrictionStanding> {
        require(!freshness.isNegative && !freshness.isZero) { "freshness must be positive" }
        if (accounts.isEmpty()) return emptyMap()
        val verifiedAt = coverage.verifiedAt()
        val fresh = verifiedAt != null && !clock.instant().isAfter(verifiedAt.plus(freshness))
        return accounts.associate { (accountId, partyId) ->
            val active = try {
                projection.findForAccount(accountId, partyId)
                    .filter { projected ->
                        val restriction = projected.restriction
                        val standingScope = restriction.identity.scope is RestrictionScope.Account ||
                            restriction.identity.scope is RestrictionScope.Party
                        restriction.active &&
                            standingScope &&
                            (
                                restriction.disposition == RestrictionDisposition.PENDING ||
                                    restriction.amount == RestrictionAmount.Full
                                )
                    }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
            if (active == null) {
                return@associate accountId to AccountRestrictionStanding(null, emptySet(), verifiedAt, false)
            }
            val standing = when {
                active.isNotEmpty() -> AccountStanding(
                    mayDebit = false,
                    mayCredit = true,
                    reason = StandingReason.ACCOUNT_RESTRICTED,
                )
                !fresh -> null
                else -> AccountStanding(mayDebit = true, mayCredit = true, reason = null)
            }
            accountId to AccountRestrictionStanding(
                standing = standing,
                activeRestrictionIds = active.mapTo(linkedSetOf()) { it.restriction.restrictionId },
                watermark = verifiedAt,
                fresh = fresh,
            )
        }
    }
}

class AccountRestrictionConflictException(message: String) : IllegalStateException(message)
