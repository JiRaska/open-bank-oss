// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import java.util.UUID

/**
 * Pause and resume of MCP_CLIENT grants. A separate store, not DelegationService's suspend and
 * reinstate: those refuse MCP_CLIENT grants by design (ADR-0383 D3 dormancy guard), because the
 * PARTY lifecycle topic must not carry them. Both writes are compare-and-set in SQL.
 */
interface McpGrantPausePort {
    /**
     * Move every ACTIVE MCP_CLIENT grant of [connectionId] (or just [grantId] when the grant has
     * no connection) to SUSPENDED with [reason], rejecting their pending proposals in the same
     * transaction. Returns how many grants were paused.
     */
    suspend fun pause(grantId: UUID, connectionId: UUID?, reason: String): Int

    /**
     * Reinstate exactly [expected] (grant id to lifecycle revision) of [partyId]'s grants, only if
     * each is still SUSPENDED with an auto-pause reason at that revision. All or nothing: returns
     * false and changes nothing if any grant moved since the customer's approval was bound to it.
     */
    suspend fun resumeAutoPaused(partyId: UUID, expected: Map<UUID, Long>): Boolean

    /**
     * A bank decision (operator, kill switch, fraud/AML) on a connection whose grants are already
     * auto-paused: provenance becomes BANK and the revision is bumped, so the customer can no
     * longer resume them. Returns how many grants were taken over.
     */
    suspend fun holdForBank(connectionId: UUID): Int

    /** True when anything other than the auto-pause holds this connection, its client or its party. */
    suspend fun hasBankHold(partyId: UUID, connectionId: UUID): Boolean
}
