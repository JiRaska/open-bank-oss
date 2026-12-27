// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.`in`

import io.smallrye.mutiny.Uni
import java.util.UUID

interface PartyOpenCreditUseCase {

    /**
     * Whether this party has credit that is not finished (#15755): a loan, a loan application, or a
     * declined application whose review is still pending. A written-off loan counts as open: the bank
     * may still claim the debt, and the caller erases the debtor's identity.
     *
     * `false` means lending holds nothing open under this id. It does not say that the party exists.
     */
    fun partyHasOpenCredit(partyId: UUID): Uni<Boolean>
}
