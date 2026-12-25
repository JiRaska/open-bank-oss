// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.lending.compliance.AprDisclosure
import com.openbank.libs.lending.compliance.CompliancePack
import com.openbank.libs.lending.compliance.CompliancePackCompiler
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.lending.compliance.PackProductType
import com.openbank.libs.lending.compliance.TerminationGround
import com.openbank.libs.lending.compliance.TerminationRules
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** A compliance pack for a jurisdiction no other test uses: withdrawal within 14 days, 1 % compensation. */
internal object ExitTestPack {
    const val JURISDICTION = "XE"

    fun activate(packs: CompliancePackRegistry) {
        val pack = CompliancePack(
            jurisdiction = JURISDICTION,
            productType = PackProductType.CONSUMER_CREDIT,
            version = 1,
            effectiveFrom = LocalDate.parse("2020-01-01"),
            coolingOffDays = 14,
            aprDisclosure = AprDisclosure("APR", "en-GB"),
            earlyRepaymentCompensationCap = BigDecimal("0.01"),
            terminationRules = TerminationRules(30, setOf(TerminationGround.DEFAULT_DPD)),
        )
        val approved = Proposal(
            id = "exit-it",
            action = CompliancePackCompiler.compile(pack),
            proposedBy = "maker",
            proposedAt = Instant.EPOCH,
            state = ProposalState.APPROVED,
            decidedBy = "checker",
            decidedAt = Instant.EPOCH,
        )
        packs.syncFrom(listOf(approved))
    }
}
