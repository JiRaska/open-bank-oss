// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.event.McpSpendingMandateChanged
import com.openbank.delegation.domain.model.McpSpendingMandate
import java.util.UUID

/** ADR-0400 D1 — persistence of one spending mandate per MCP grant. */
interface McpSpendingMandateRepository {
    suspend fun find(grantId: UUID): McpSpendingMandate?

    /** Compare-and-set on [expectedRevision] under the grant lock; commits [event] with the write. */
    suspend fun write(
        expectedRevision: Long?,
        grantId: UUID,
        next: McpSpendingMandate?,
        event: (McpSpendingMandate?) -> McpSpendingMandateChanged,
    ): McpSpendingMandate?
}

class McpSpendingMandateConflictException : RuntimeException("spending mandate changed concurrently")
