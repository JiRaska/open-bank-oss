// SPDX-License-Identifier: Apache-2.0
package com.openbank.libs.approval.web

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.InMemoryApprovalStore
import com.openbank.libs.approval.MakerActorKind
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test

class ReviewedApprovalsTest {
    private val store = InMemoryApprovalStore()
    private val reviewed = ReviewedApprovals(store, ACTION)

    private fun staff(
        account: String,
        person: String?,
        strong: Boolean = true,
        tenant: String? = null,
    ): SecurityIdentity {
        val token = mockk<JsonWebToken>(relaxed = true) {
            every { name } returns account
            every { subject } returns "subject-$account"
            every { getClaim<Any?>("preferred_username") } returns account
            every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
            every { getClaim<Any?>("person_id") } returns person
            every { getClaim<Any?>("tenant") } returns tenant
            every { getClaim<Any?>("amr") } returns if (strong) listOf("otp") else listOf("pwd")
            every { getClaim<Any?>("client_id") } returns null
            every { getClaim<Any?>("clientId") } returns null
        }
        return mockk { every { principal } returns token }
    }

    private suspend fun draft(
        person: String? = "p1",
        action: String = ACTION,
        summary: String = SUMMARY,
        channel: MakerActorKind = MakerActorKind.HUMAN,
        tenant: String? = null,
    ) = store.createByPerson(
        action,
        "target",
        "maker",
        person,
        binding = ApprovalRequestBinding("a".repeat(64), summary, tenant),
        makerActorKind = channel,
    )

    @Test
    fun `native review requires a tenant bound at issue time and a different checker`(): Unit = runBlocking {
        for (action in listOf("transaction.reverse", "sctInstPayment.recall")) {
            val api = ReviewedApprovals(store, action)
            val same = staff("checker", "p2", tenant = "bank-a")
            val missing = draft(action = action)
            assertThatThrownBy { runBlocking { api.inspect(missing.id, same) } }
                .isInstanceOf(ForbiddenException::class.java)
            val row = draft(action = action, tenant = "bank-a", summary = SUMMARY.replace(ACTION, action))
            val vote = ReviewedDisposition(true, row.requestFingerprint!!, action, row.createdAt.toString())
            for (who in listOf(staff("checker", "p2"), staff("checker", "p2", tenant = "bank-b"))) {
                assertThatThrownBy {
                    runBlocking { api.inspect(row.id, who) }
                }.isInstanceOf(ForbiddenException::class.java)
                assertThatThrownBy {
                    runBlocking { api.decide(row.id, vote, who) }
                }.isInstanceOf(ForbiddenException::class.java)
                assertThatThrownBy {
                    runBlocking { ApprovalEndpointSupport(store).decide(row.id, DecideApprovalRequest(true)) { who } }
                }.isInstanceOf(ForbiddenException::class.java)
            }
            val alias = staff("maker-alias", "p1", tenant = "bank-a")
            assertThatThrownBy {
                runBlocking { api.decide(row.id, vote, alias) }
            }.isInstanceOf(ForbiddenException::class.java)
            assertThat(api.inspect(row.id, same).status).isEqualTo(200)
            assertThat(api.decide(row.id, vote, same).status).isEqualTo(200)
        }
    }

    @Test
    fun `a bound disposition records a vote only and cannot be changed or replayed`(): Unit = runBlocking {
        for (approve in listOf(true, false)) {
            val row = draft()
            val checker = staff("checker", "p2")
            val input = ReviewedDisposition(approve, row.requestFingerprint!!, ACTION, row.createdAt.toString())
            assertThat(reviewed.inspect(row.id, checker).status).isEqualTo(200)
            val changes = listOf(
                input.copy(requestFingerprint = "b"),
                input.copy(action = "balance.debit"),
                input.copy(createdAt = "stale"),
            )
            for (bad in changes) {
                assertThatThrownBy { runBlocking { reviewed.decide(row.id, bad, checker) } }
                    .isInstanceOf(ClientErrorException::class.java)
            }
            val receipt = reviewed.decide(row.id, input, checker).entity as ApprovalResponse
            assertThat(receipt.status).isEqualTo(if (approve) "APPROVED" else "REJECTED")
            assertThat(receipt.decidedBy).isEqualTo("checker")
            assertThatThrownBy { runBlocking { reviewed.decide(row.id, input.copy(approve = !approve), checker) } }
                .isInstanceOf(ClientErrorException::class.java)
        }
    }

    @Test
    fun `a renamed maker or missing person or missing second factor cannot cast either vote`(): Unit = runBlocking {
        val row = draft()
        val aliases = listOf(
            staff("maker", "p2"),
            staff("other", "p1"),
            staff("other", null),
            staff("other", "p2", false),
        )
        for (identity in aliases) {
            for (approve in listOf(true, false)) {
                val input = ReviewedDisposition(approve, row.requestFingerprint!!, ACTION, row.createdAt.toString())
                assertThatThrownBy { runBlocking { reviewed.decide(row.id, input, identity) } }
                    .isInstanceOf(ForbiddenException::class.java)
            }
        }
        assertThat(store.find(row.id)?.status).isEqualTo(ApprovalStatus.PENDING)
    }

    @Test
    fun `legacy disposition cannot fall back to account-only review on native commands`(): Unit = runBlocking {
        val row = draft()
        val support = ApprovalEndpointSupport(store)
        val invalid = listOf(
            staff("second-account", "P1"),
            staff("MaKeR", "p2"),
            staff("checker", null),
            staff("checker", "p2", false),
        )
        for (reviewer in invalid) {
            for (approve in listOf(true, false)) {
                assertThatThrownBy {
                    runBlocking { support.decide(row.id, DecideApprovalRequest(approve)) { reviewer } }
                }.isInstanceOf(ForbiddenException::class.java)
            }
        }
        assertThat(store.find(row.id)?.status).isEqualTo(ApprovalStatus.PENDING)
        val incomplete = draft(summary = "***")
        assertThatThrownBy {
            runBlocking { support.decide(incomplete.id, DecideApprovalRequest(true)) { staff("checker", "p2") } }
        }.isInstanceOf(ClientErrorException::class.java)
        val receipt = support.decide(row.id, DecideApprovalRequest(true)) { staff("checker", "p2") }
        assertThat(receipt.status).isEqualTo(200)
    }

    @Test
    fun `legacy rows, other domains, incomplete evidence and machine initiators stay undecided`(): Unit = runBlocking {
        val checker = staff("checker", "p2")
        val ineligible = listOf(
            draft(null),
            draft(action = "ledger.reverse"),
            draft(summary = "other target"),
            draft(summary = SUMMARY + "***"),
            draft(channel = MakerActorKind.SERVICE_ACCOUNT),
            store.create(ACTION, "target", "maker"),
        )
        for (row in ineligible) {
            assertThatThrownBy { runBlocking { reviewed.inspect(row.id, checker) } }
                .isInstanceOf(ClientErrorException::class.java)
            assertThat(store.find(row.id)?.status).isEqualTo(ApprovalStatus.PENDING)
        }
    }

    @Test
    fun `generic staff decisions cannot dispose a domain operator proposal`(): Unit = runBlocking {
        val request = draft(action = "operator.account.close")
        assertThatThrownBy {
            runBlocking {
                ApprovalEndpointSupport(store).decide(request.id, DecideApprovalRequest(true)) {
                    staff("checker", "p2")
                }
            }
        }.isInstanceOf(ForbiddenException::class.java)
        assertThat(store.find(request.id)?.status).isEqualTo(ApprovalStatus.PENDING)
    }

    private companion object {
        const val ACTION = "balance.credit"
        const val SUMMARY =
            "action=balance.credit endpoint=BalanceResource#credit resource=target args={\"amount\":\"1.00\"}"
    }
}
