// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.application.port.`in`

import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RevisionOutcome

/** Result of projecting one restriction snapshot into the posting fence. */
data class RestrictionProjection(val outcome: RevisionOutcome, val accountRevision: Long)

/** The only production path that enrolls an account into the ledger posting fence. */
interface RestrictionProjectionUseCase {
    suspend fun project(restriction: Restriction): RestrictionProjection
}
