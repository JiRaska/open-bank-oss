// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import java.math.BigDecimal
import java.util.UUID

/** Every field nullable: absence is a 400. [posting] is the exact POST /api/v1/journals body. */
data class RestrictionPermitRequest(
    val accountId: UUID? = null,
    val currency: String? = null,
    val amount: BigDecimal? = null,
    val transactionId: UUID? = null,
    val accountRevision: Long? = null,
    val verificationRef: UUID? = null,
    val actorPartyId: UUID? = null,
    val reservationRef: UUID? = null,
    val expiresAt: String? = null,
    val posting: PostJournalRequest? = null,
)

data class RestrictionPermitResponse(val issued: Boolean)

/** [revision] is null exactly when [enrolled] is false; released-transaction tombstones still apply. */
data class RestrictionAccountResponse(val accountId: UUID, val enrolled: Boolean, val revision: Long?)

/** Outcome of revoking one transaction's forward-leg permit on one pocket. */
enum class PermitRevocation { BOOKED, REVOKED, OPEN, NONE }

data class RestrictionPermitRevocationResponse(val transactionId: UUID, val outcome: PermitRevocation)
