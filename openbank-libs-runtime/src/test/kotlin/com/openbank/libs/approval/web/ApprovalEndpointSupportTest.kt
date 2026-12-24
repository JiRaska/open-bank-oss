// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.InMemoryApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.observability.DomainMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal

class ApprovalEndpointSupportTest {

    private val store = InMemoryApprovalStore()
    private val support = ApprovalEndpointSupport(store)

    private fun identityOf(name: String?): SecurityIdentity =
        mockk<SecurityIdentity> { every { principal } returns name?.let { Principal { it } } }

    @Test
    fun `a maker cannot approve their own request, and the approval stays PENDING`(): Unit = runBlocking {
        val approval = store.create("opsmessage.compose", null, "maker-1")

        assertThatThrownBy {
            runBlocking {
                support.decide(approval.id, DecideApprovalRequest(approve = true)) { identityOf("maker-1") }
            }
        }.isInstanceOf(SelfApprovalNotAllowedException::class.java)

        assertThat(store.find(approval.id)!!.status).isEqualTo(ApprovalStatus.PENDING)
    }

    @Test
    fun `a maker cannot reject their own request either`(): Unit = runBlocking {
        val approval = store.create("opsmessage.compose", null, "maker-1")

        assertThatThrownBy {
            runBlocking {
                support.decide(approval.id, DecideApprovalRequest(approve = false)) { identityOf("maker-1") }
            }
        }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
    }

    @Test
    fun `a different checker approves, and the response carries the wire shape`(): Unit = runBlocking {
        val approval = store.create(
            "opsmessage.compose",
            "res-1",
            "maker-1",
            makerActorKind = MakerActorKind.AI_AGENT,
        )

        val response = support.decide(approval.id, DecideApprovalRequest(approve = true)) { identityOf("checker-1") }

        assertThat(response.status).isEqualTo(200)
        val body = response.entity as ApprovalResponse
        // Every field of PendingApproval -> ApprovalResponse (toApprovalResponse()), pinned here
        // because this is the only mapping test the move to libs-runtime (#11079) left behind —
        // transaction-service's own ApprovalResourceMappingTest asserted `id` and `action` too,
        // and those two were not otherwise covered anywhere in this class.
        assertThat(body.id).isEqualTo(approval.id)
        assertThat(body.action).isEqualTo("opsmessage.compose")
        assertThat(body.status).isEqualTo("APPROVED")
        assertThat(body.decidedBy).isEqualTo("checker-1")
        assertThat(body.makerId).isEqualTo("maker-1")
        assertThat(body.makerActorKind).isEqualTo("AI_AGENT")
        assertThat(body.resourceId).isEqualTo("res-1")
        assertThat(body.createdAt).isEqualTo(approval.createdAt.toString())
    }

    private val registry = SimpleMeterRegistry()
    private val domainMetrics = DomainMetrics().apply {
        registryInstance = mockk {
            every { isResolvable } returns true
            every { get() } returns this@ApprovalEndpointSupportTest.registry
        }
    }

    private fun support(requirePerson: Boolean) =
        ApprovalEndpointSupport(store, { requirePerson }, { domainMetrics })

    private fun decidedWithoutPerson() =
        registry.find("openbank.authz.four_eyes").tag("outcome", "decided_without_person").counter()?.count() ?: 0.0

    private fun staff(account: String, person: String?): SecurityIdentity {
        val jwt = mockk<JsonWebToken> {
            every { name } returns account
            every { getClaim<Any?>("person_id") } returns person
            every { getClaim<Any?>("amr") } returns null
        }
        return mockk { every { principal } returns jwt }
    }

    private suspend fun pendingBy(person: String?, kind: MakerActorKind = MakerActorKind.HUMAN) =
        store.createByPerson("opsmessage.compose", null, "maker-1", person, makerActorKind = kind)

    @Test
    fun `the checker's person comes from the token, so a second account of the maker is refused`(): Unit =
        runBlocking {
            val approval = pendingBy("EMP-1")
            assertThatThrownBy {
                runBlocking {
                    support.decide(approval.id, DecideApprovalRequest(approve = true)) { staff("maker-1b", "EMP-1") }
                }
            }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
            assertThat(store.find(approval.id)!!.status).isEqualTo(ApprovalStatus.PENDING)
        }

    @Test
    fun `by default a decision without a person on either side is allowed and counted`(): Unit = runBlocking {
        val lenient = support(requirePerson = false)
        for ((maker, checker) in listOf(null to "EMP-2", "EMP-1" to null)) {
            val approval = pendingBy(maker)
            val response = lenient.decide(approval.id, DecideApprovalRequest(true)) { staff("checker-1", checker) }
            assertThat(response.status).isEqualTo(200)
        }
        assertThat(decidedWithoutPerson()).isEqualTo(2.0)

        val bound = pendingBy("EMP-1")
        lenient.decide(bound.id, DecideApprovalRequest(true)) { staff("checker-1", "EMP-2") }
        assertThat(decidedWithoutPerson()).isEqualTo(2.0)
    }

    @Test
    fun `when a person id is required a decision missing one is refused and nothing is written`(): Unit =
        runBlocking {
            val strict = support(requirePerson = true)
            for ((maker, checker) in listOf(null to "EMP-2", "EMP-1" to null)) {
                val approval = pendingBy(maker)
                assertThatThrownBy {
                    runBlocking {
                        strict.decide(approval.id, DecideApprovalRequest(true)) { staff("checker-1", checker) }
                    }
                }.isInstanceOf(ForbiddenException::class.java)
                assertThat(store.find(approval.id)!!.status).isEqualTo(ApprovalStatus.PENDING)
            }
        }

    @Test
    fun `when a person id is required two persons decide, and a machine maker needs none`(): Unit = runBlocking {
        val strict = support(requirePerson = true)
        for (approval in listOf(pendingBy("EMP-1"), pendingBy(null, MakerActorKind.AI_AGENT))) {
            val response = strict.decide(approval.id, DecideApprovalRequest(true)) { staff("checker-1", "EMP-2") }
            assertThat(response.status).isEqualTo(200)
        }
        assertThat(decidedWithoutPerson()).isZero()
    }

    @Test
    fun `when a person id is required the maker is still told they may not decide their own request`(): Unit =
        runBlocking {
            val approval = pendingBy(null)
            assertThatThrownBy {
                runBlocking {
                    support(requirePerson = true)
                        .decide(approval.id, DecideApprovalRequest(true)) { staff("maker-1", null) }
                }
            }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }

    @Test
    fun `a record issued with a cut summary can be rejected but not approved`(): Unit = runBlocking {
        val cut = store.create(
            "opsmessage.compose",
            null,
            "maker-1",
            binding = ApprovalRequestBinding("fp", "x".repeat(1023) + "…"),
        )
        assertThatThrownBy {
            runBlocking { support.decide(cut.id, DecideApprovalRequest(approve = true)) { identityOf("checker-1") } }
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("shortened summary")
        assertThat(store.find(cut.id)!!.status).isEqualTo(ApprovalStatus.PENDING)

        support.decide(cut.id, DecideApprovalRequest(approve = false)) { identityOf("checker-1") }
        assertThat(store.find(cut.id)!!.status).isEqualTo(ApprovalStatus.REJECTED)
    }

    @Test
    fun `a full summary of the same length, or one ending in an ellipsis, is approved`(): Unit = runBlocking {
        for (summary in listOf("x".repeat(1024), "x".repeat(1024) + "…", "short…")) {
            val binding = ApprovalRequestBinding("fp", summary)
            val whole = store.create("opsmessage.compose", null, "maker-1", binding = binding)
            support.decide(whole.id, DecideApprovalRequest(approve = true)) { identityOf("checker-1") }
            assertThat(store.find(whole.id)!!.status).isEqualTo(ApprovalStatus.APPROVED)
        }
    }

    @Test
    fun `an unknown id is a 404`() {
        assertThatThrownBy {
            runBlocking { support.decide("nope", DecideApprovalRequest(approve = true)) { identityOf("checker-1") } }
        }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `a null body is an IllegalArgumentException (400), not an NPE (500)`() {
        assertThatThrownBy {
            runBlocking { support.decide("any", null) { identityOf("checker-1") } }
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a null body is rejected WITHOUT ever resolving the identity`(): Unit = runBlocking {
        // Regression for #11033: the pilot migration (#10917) passed a pre-resolved checker id
        // string (`checkerId(identity)` evaluated at the call site), so `identity` was touched
        // before the null-body check ran at all. That broke consent-service's
        // `ApprovalNullBodyTest`, which constructs a resource with an UNINITIALIZED
        // `SecurityIdentity` specifically to prove a malformed request never reaches
        // authorization-adjacent code. This test pins the fix at the libs-runtime layer: a mock
        // whose `.principal` getter would fail the test if invoked must never be touched when the
        // body is null.
        val untouched = mockk<SecurityIdentity>()

        assertThatThrownBy {
            runBlocking { support.decide("any", null) { untouched } }
        }.isInstanceOf(IllegalArgumentException::class.java)

        verify(exactly = 0) { untouched.principal }
    }

    @Test
    fun `listPending clamps limit into 1 to MAX and returns only PENDING`(): Unit = runBlocking {
        repeat(3) { store.create("a", null, "maker-$it") }
        val decided = store.create("a", null, "maker-x")
        store.decide(decided.id, "checker-1", true)

        @Suppress("UNCHECKED_CAST")
        val all = support.listPending(10_000).entity as List<ApprovalResponse>
        assertThat(all).hasSize(3).allMatch { it.status == "PENDING" }

        @Suppress("UNCHECKED_CAST")
        val one = support.listPending(-5).entity as List<ApprovalResponse>
        assertThat(one).hasSize(1)
    }

    @Test
    fun `listPending projects the ADR-0227 D1 canonical fields additively`(): Unit = runBlocking {
        store.create(
            "opsmessage.compose",
            "res-9",
            "maker-9",
            binding = ApprovalRequestBinding(
                fingerprint = "f".repeat(64),
                summary = "POST /api/v1/ops-messages",
            ),
        )

        @Suppress("UNCHECKED_CAST")
        val body = (support.listPending(10).entity as List<ApprovalResponse>).single()

        // Original ADR-0155 shape is unchanged.
        assertThat(body.id).isNotBlank()
        assertThat(body.action).isEqualTo("opsmessage.compose")
        assertThat(body.status).isEqualTo("PENDING")
        // D1 projection: sourced fields.
        assertThat(body.summary).isEqualTo("POST /api/v1/ops-messages")
        assertThat(body.domain).isEqualTo("unknown") // no quarkus.application.name in a plain unit test
        // D1 projection: fields nothing persisted can source yet — absent, never invented.
        assertThat(body.amount).isNull()
        assertThat(body.currency).isNull()
        assertThat(body.payloadRef).isNull()
        // The service side cannot see rules.yaml action-class metadata; the BFF re-derives this.
        assertThat(body.riskClass).isEqualTo("UNKNOWN")
    }

    @Test
    fun `checkerId uses principal name and falls back to anonymous`() {
        val named = mockk<SecurityIdentity> { every { principal } returns Principal { "alice" } }
        val none = mockk<SecurityIdentity> { every { principal } returns null }
        assertThat(ApprovalEndpointSupport.checkerId(named)).isEqualTo("alice")
        assertThat(ApprovalEndpointSupport.checkerId(none)).isEqualTo("anonymous")
    }
}
