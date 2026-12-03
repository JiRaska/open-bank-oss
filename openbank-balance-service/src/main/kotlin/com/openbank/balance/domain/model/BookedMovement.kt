// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.domain.model

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * One ledger posting that moved a pocket's booked balance: a row of the dated projection audit
 * (`ledger_projection_event`). The booked balance a point-in-time read reports is, by construction,
 * the opening anchor plus the sum of these deltas, so a statement built from them reconciles to that
 * balance exactly. [delta] is signed (credit positive, debit negative); [entryDate] is the ledger
 * value/entry date the point-in-time rewind keys on.
 */
data class BookedMovement(
    val journalEntryId: UUID,
    val transactionId: UUID,
    val entryDate: LocalDate,
    val delta: BigDecimal,
)
