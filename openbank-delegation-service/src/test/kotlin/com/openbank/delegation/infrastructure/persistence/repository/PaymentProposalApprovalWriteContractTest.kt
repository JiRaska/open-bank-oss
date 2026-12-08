// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class PaymentProposalApprovalWriteContractTest {

    private val source = File(
        "src/main/kotlin/com/openbank/delegation/infrastructure/persistence/repository/" +
            "PaymentProposalRepositoryImpl.kt",
    ).readText()

    @Test
    fun `approval update carries checked mandate and fraud evidence together`() {
        val sql = source.substringAfter("const val UPDATE_APPROVAL_SQL = \"\"\"")
            .substringBefore("\n        \"\"\"")

        assertThat(sql).contains(
            "checked_mandate_id = :mandate",
            "checked_mandate_revision = :mandateRevision",
            "fraud_evidence_status = :fraudStatus",
            "fraud_verdict = :fraudVerdict",
            "fraud_shadow_verdict = :fraudShadowVerdict",
            "fraud_unavailable_cause = :fraudUnavailableCause",
        )
    }

    @Test
    fun `approval without a mandate still selects the evidence-writing update`() {
        val write = source.substringAfter("private fun write(").substringBefore("\n    private fun ")

        assertThat(write).contains("val approvalWrite =")
        assertThat(write).contains("current.status == PaymentProposalStatus.PENDING")
        assertThat(write).contains("next.status == PaymentProposalStatus.APPROVED")
        assertThat(write).contains("UPDATE_APPROVAL_SQL")
        assertThat(write).doesNotContain("val update = if (checked == null)")
    }
}
