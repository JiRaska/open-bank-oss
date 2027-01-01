// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.application.usecase.PaymentJournalFactory
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.infrastructure.client.PostJournalRequest
import java.util.UUID

/** The journal of a payment. The key is the same for every attempt, so the ledger posts it once. */
internal fun Transaction.toJournalRequest(createdBy: UUID) = PostJournalRequest(
    idempotencyKey = "workflow-$id-ledger",
    transactionId = id,
    entryDate = bookingDate.toString(),
    valueDate = valueDate.toString(),
    description = description,
    lines = PaymentJournalFactory.buildLines(this),
    createdBy = createdBy,
)
