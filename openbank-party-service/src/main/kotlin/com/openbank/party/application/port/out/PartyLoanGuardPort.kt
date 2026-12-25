// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.port.out

import java.util.UUID

/** Lending's answer for the erasure guard. **Fail-closed**: an answer that cannot be established throws. */
interface PartyLoanGuardPort {
    suspend fun hasOpenCredit(partyId: UUID): Boolean
}
