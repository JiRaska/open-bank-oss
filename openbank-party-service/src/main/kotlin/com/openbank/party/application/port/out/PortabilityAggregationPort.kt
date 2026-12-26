// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.port.out

import com.openbank.party.domain.model.PortabilityAccount
import com.openbank.party.domain.model.PortabilityCard
import java.util.UUID

/**
 * Outbound port for the GDPR Art. 20 portability aggregation (ADR-0204): fetches the subject's
 * accounts (with transaction history) and card metadata from the owning services. Best-effort
 * like [GdprAggregationPort] — a downstream outage never blocks the subject's request. A slice that
 * could not be read is null, never empty, so the export can name it as missing; the same holds for
 * [PortabilityAccount.transactions]. A 401/403 fails hard.
 */
interface PortabilityAggregationPort {
    suspend fun fetchAccountsWithTransactions(partyId: UUID): List<PortabilityAccount>?
    suspend fun fetchCards(partyId: UUID): List<PortabilityCard>?
}
