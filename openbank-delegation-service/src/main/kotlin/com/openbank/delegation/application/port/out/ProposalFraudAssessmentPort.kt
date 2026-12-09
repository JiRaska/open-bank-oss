// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import java.time.OffsetDateTime

/** Scores a proposal before the single approval transaction; the result is evidence, never a gate. */
interface ProposalFraudAssessmentPort {
    suspend fun assess(proposal: PaymentProposal, now: OffsetDateTime): ProposalFraudEvidence
}
