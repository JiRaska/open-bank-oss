// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.model.PaymentProposal

/** Observations of committed proposal outcomes. A customer decision is distinct from a grant ending. */
interface PaymentProposalFunnel {
    enum class Stage {
        CREATED,
        DEDUPLICATED,
        REFUSED_LIMIT,
        APPROVED,
        REJECTED,
        EXPIRED,
    }

    fun record(stage: Stage, proposal: PaymentProposal)
}
