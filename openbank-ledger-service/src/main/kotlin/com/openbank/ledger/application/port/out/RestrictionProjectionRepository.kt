// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.application.port.out

import com.openbank.ledger.application.port.`in`.RestrictionProjection
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.restriction.Restriction
import java.util.UUID

interface RestrictionProjectionRepository {
    /**
     * Under the account's restriction lock, in ONE transaction: evaluate the revision fence against
     * the stored snapshot and, on APPLY only, store it, advance the account revision and persist
     * the outbox message built from the new revision. CONFLICT is thrown, never stored.
     */
    suspend fun project(
        restriction: Restriction,
        accountId: UUID,
        outbox: (accountRevision: Long) -> OutboxMessage,
    ): RestrictionProjection
}
