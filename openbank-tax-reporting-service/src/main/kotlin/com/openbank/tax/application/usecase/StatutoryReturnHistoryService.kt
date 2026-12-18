// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.application.usecase

import com.openbank.tax.application.port.out.StatutoryReturnHistoryRepository
import com.openbank.tax.domain.returns.ReturnHistoryCursor
import com.openbank.tax.domain.returns.ReturnHistoryFilter
import com.openbank.tax.domain.returns.StatutoryReturn
import jakarta.enterprise.context.ApplicationScoped

/** A page of [StatutoryReturn] headers (no lines) and the cursor of the next page, if any. */
data class ReturnHistoryPage(val returns: List<StatutoryReturn>, val next: ReturnHistoryCursor?)

/** The reporting officer's register: read-only, never a path to a lifecycle transition. */
@ApplicationScoped
class StatutoryReturnHistoryService(
    private val history: StatutoryReturnHistoryRepository,
    private val returns: StatutoryReturnService,
) {
    /** Fetches one row beyond [limit] to learn whether another page exists, without a COUNT. */
    suspend fun page(filter: ReturnHistoryFilter, after: ReturnHistoryCursor?, limit: Int): ReturnHistoryPage {
        require(limit in 1..MAX_HISTORY_PAGE) { "limit must be between 1 and $MAX_HISTORY_PAGE (got $limit)" }
        val rows = history.history(filter, after, limit + 1)
        val page = rows.take(limit)
        val next = if (rows.size > limit) page.last().let { ReturnHistoryCursor(it.assembledAt, it.id) } else null
        return ReturnHistoryPage(page, next)
    }

    /**
     * Every revision, unpaged, HEADERS ONLY — backs the deprecated `GET /api/v1/statutory-returns`.
     * The list response never carried lines, so loading them per revision (as the lifecycle
     * repository does) was an N+1 whose result was thrown away.
     */
    suspend fun all(): List<StatutoryReturn> = history.allHeaders()

    /** Every revision of the same return, entity and period as [id] — the correction chain, oldest first. */
    suspend fun revisionsOf(id: java.util.UUID): List<StatutoryReturn> {
        val anchor = returns.get(id)
        return history.revisions(anchor.catalogueId, anchor.returnCode, anchor.entityId, anchor.period)
    }

    companion object {
        const val MAX_HISTORY_PAGE = 200
    }
}
