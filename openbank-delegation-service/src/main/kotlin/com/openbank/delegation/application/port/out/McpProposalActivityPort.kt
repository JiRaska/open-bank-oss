// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import java.time.OffsetDateTime
import java.util.UUID

/**
 * Bounded, index-backed counts over this service's own proposal rows, read by the anomaly
 * auto-pause. Never loads proposal instructions.
 */
interface McpProposalActivityPort {

    /** Proposals made under [grantId] at or after [since]. */
    suspend fun countForGrantSince(grantId: UUID, since: OffsetDateTime): Int

    /**
     * Of the party's (at most [maxRecent] newest) proposals at or after [since] with an external
     * creditor, how many go to a creditor the party never proposed to BEFORE [since]. The history
     * side is exact (any age), not a row window, so a busy day cannot make an old payee look new.
     */
    suspend fun newPayeeProposalsSince(partyId: UUID, since: OffsetDateTime, maxRecent: Int): Int

    /** Distinct DPoP key thumbprints on the party's MCP grants for [clientId] created at or after [since]. */
    suspend fun distinctKeysForClientSince(partyId: UUID, clientId: String, since: OffsetDateTime): Int
}
