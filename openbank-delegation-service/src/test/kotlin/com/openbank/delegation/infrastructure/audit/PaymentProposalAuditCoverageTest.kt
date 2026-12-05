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

    /**
     * Lock order (#18009 review): the producer's chain-head lock must be the LAST lock a proposal
     * transaction takes, and overlapping proposal rows must always be locked in id order. A create
     * that expires stale rows and a grant revoke that rejects them otherwise deadlock (40P01), and
     * the victim can be the revoke, leaving the grant ACTIVE.
     */
    @Test
    fun `stale rows are locked in id order before the first chain-head write`() {
        val expire = bodyOf("fun expireStale(")
        assertThat(expire).contains("LOCK_STALE_SQL").contains("write(session,")
        assertThat(expire.indexOf("LOCK_STALE_SQL")).isLessThan(expire.indexOf("write(session,"))
        assertThat(expire).contains("sortedBy { it.id }")
        val lockSql = source.substringAfter("const val LOCK_STALE_SQL").substringBefore("\n        const val ")
        assertThat(lockSql).contains("ORDER BY id").contains("FOR UPDATE")
    }

    @Test
    fun `the set-based grant rejection locks its rows in id order before touching the head`() {
        val rejectSql = source.substringAfter("const val REJECT_BY_GRANT_SQL").substringBefore("returning")
        assertThat(rejectSql).contains("order by id").contains("for update")
    }

    @Test
    fun `a system rejection can never read as the customer's decision`() {
        assertThat(PaymentProposalAudit.operationOf(PaymentProposalStatus.REJECTED, ProposalActor.System))
            .isEqualTo("payment-proposal.system_rejected")
        val customer = ProposalActor.Customer(UUID.randomUUID())
        assertThat(PaymentProposalAudit.operationOf(PaymentProposalStatus.REJECTED, customer))
            .isEqualTo("payment-proposal.rejected")
    }
}
