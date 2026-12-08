// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction

internal interface RecordOnlyTestRepository : TransactionRepository {
    override suspend fun saveBranchReversal(
        original: Transaction,
        reversal: Transaction,
        originalEvent: OutboxMessage,
        reversalEvent: OutboxMessage,
    ): Transaction = error("Record-only transactions must not save a branch reversal")
}
