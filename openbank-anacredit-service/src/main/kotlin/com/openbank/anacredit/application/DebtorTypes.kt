// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.application

import com.openbank.anacredit.application.port.out.DebtorTypePort
import com.openbank.anacredit.domain.model.CounterpartyType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

private const val PARALLEL_LOOKUPS = 8

/** A few at a time: a book has thousands of debtors, and the register serves customers too. */
internal suspend fun DebtorTypePort.typesOf(debtorIds: List<UUID>): Map<UUID, CounterpartyType?> =
    debtorIds.distinct().chunked(PARALLEL_LOOKUPS).flatMap { chunk ->
        coroutineScope { chunk.map { id -> async { id to typeOf(id) } }.awaitAll() }
    }.toMap()
