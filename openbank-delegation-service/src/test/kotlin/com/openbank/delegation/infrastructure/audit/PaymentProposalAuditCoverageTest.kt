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
        listOf(
            "fun decideCreate(",
            "fun approveWithinMandate(",
            "fun rejectPendingForGrants(",
            "fun expireRow(",
        ).forEach { path ->
            val body = bodyOf(path)
            assertThat(body.contains("recordChange(") || body.contains("write(session,"))
                .describedAs("%s reaches recordChange", path).isTrue()
        }
    }

    /**
     * Lock order, generalised (#18009 re-review): a port method that returns `Uni` joins the
     * CALLER's transaction and writes the chain head. Called once per item inside a loop, the
     * second call locks its proposal rows while the transaction already holds the head from the
     * first — the inversion a connection revoke had. Such a method must take the whole set in one
     * call (it locks every row before the first head write), so no main source may call one from
     * a loop body. The suspend methods open their own transaction and are exempt.
     */
    @Test
    fun `no transaction-joining head-writing repository method is called from inside a loop`() {
        val port = File(
            "src/main/kotlin/com/openbank/delegation/application/port/out/PaymentProposalRepository.kt",
        ).readText()
        val joining = Regex("""\n    fun (\w+)\([^)]*\)\s*:\s*[\w.]*Uni<""").findAll(port)
            .map { it.groupValues[1] }.toList()
        assertThat(joining).contains("rejectPendingForGrants")
        val offenders = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
            .flatMap { file -> loopCalls(file.readText(), joining).map { "${file.name}: $it" } }
            .toList()
        assertThat(offenders).describedAs("head-writing calls inside a loop").isEmpty()
    }

    @Test
    fun `the loop scanner flags the per-grant loop a connection revoke used to have`() {
        val old = """
            rows.forEach { row ->
                closed = closed.flatMap { proposals.rejectPendingForGrant(grantId, revokedAt) }
            }
        """
        assertThat(loopCalls(old, listOf("rejectPendingForGrant"))).hasSize(1)
        assertThat(loopCalls("proposals.rejectPendingForGrants(ids, now)", listOf("rejectPendingForGrants")))
            .isEmpty()
    }

    /** Calls of [methods] whose enclosing brace/paren blocks include a loop opener. */
    private fun loopCalls(text: String, methods: List<String>): List<String> = methods.flatMap { m ->
        Regex("""\.$m\(""").findAll(text).mapNotNull { hit ->
            var depth = 0
            var i = hit.range.first - 1
            var inLoop = false
            while (i >= 0 && !inLoop) {
                when (text[i]) {
                    '}' -> depth++
                    '{' -> if (depth == 0) {
                        val lineStart = text.lastIndexOf('\n', i) + 1
                        val opener = text.substring(lineStart, i + 1)
                        if (Regex("""(forEach|forEachIndexed|onEach|\bfor\s*\(|\bwhile\s*\(|repeat\()""")
                                .containsMatchIn(opener)
                        ) {
                            inLoop = true
                        }
                    } else {
                        depth--
                    }
                }
                i--
            }
            if (inLoop) m else null
        }.toList()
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
