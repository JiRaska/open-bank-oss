// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalActor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID

/**
 * ADR-0401 D5: no proposal state change may be recorded without its hash-linked audit record.
 * The guarantee is structural: `PaymentProposalRepositoryImpl.recordChange` is the only place that
 * writes the lifecycle outbox, and it always appends the audit record in the same transaction.
 * This test fails the moment any other path in the adapter writes the outbox directly — the shape
 * the set-based grant rejection had before this rule.
 */
class PaymentProposalAuditCoverageTest {
    private val source = File(
        "src/main/kotlin/com/openbank/delegation/infrastructure/persistence/repository/" +
            "PaymentProposalRepositoryImpl.kt",
    ).readText()

    @Test
    fun `the lifecycle outbox is written in exactly one place, and that place appends the audit record`() {
        assertThat(Regex("""persistInTransaction\(""").findAll(source).count()).isEqualTo(1)
        val choke = source.substringAfter("private fun recordChange(").substringBefore("\n    private fun ")
        assertThat(choke).contains("persistInTransaction(").contains("auditChain.append(")
    }

    @Test
    fun `every status-changing path goes through the choke point`() {
        // write() itself must reach the choke point...
        assertThat(bodyOf("fun write(")).contains("recordChange(")
        // ...and every other status-changing path calls recordChange directly or goes through write():
        // create (PENDING), the set-based grant rejection, and the expiry sweep (one row per transaction).
        listOf("fun decideCreate(", "fun rejectPendingForGrant(", "fun expireRow(").forEach { path ->
            val body = bodyOf(path)
            assertThat(body.contains("recordChange(") || body.contains("write(session,"))
                .describedAs("%s reaches recordChange", path).isTrue()
        }
    }

    private fun bodyOf(signature: String): String = source.substringAfter(signature)
        .substringBefore("\n    private fun ")
        .substringBefore("\n    override ")

    @Test
    fun `a system rejection can never read as the customer's decision`() {
        assertThat(PaymentProposalAudit.operationOf(PaymentProposalStatus.REJECTED, ProposalActor.System))
            .isEqualTo("payment-proposal.system_rejected")
        val customer = ProposalActor.Customer(UUID.randomUUID())
        assertThat(PaymentProposalAudit.operationOf(PaymentProposalStatus.REJECTED, customer))
            .isEqualTo("payment-proposal.rejected")
    }
}
