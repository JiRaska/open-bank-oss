// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.port.out

import com.openbank.balance.domain.model.BookedMovement
import java.time.LocalDate
import java.util.UUID

/** Read-only view of the dated ledger-projection audit, for statement period close. */
interface BookedMovementReadPort {

    /**
     * Postings applied to ([accountId], [currency]) with `from <= entry_date <= to`, in a stable
     * order (entry date, journal entry id) so that offset paging is deterministic.
     */
    suspend fun listBookedMovements(
        accountId: UUID,
        currency: String,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
        offset: Int,
    ): List<BookedMovement>
}
