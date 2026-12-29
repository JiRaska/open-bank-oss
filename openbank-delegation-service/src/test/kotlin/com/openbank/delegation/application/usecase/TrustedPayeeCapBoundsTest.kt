// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.AppliedChange
import com.openbank.delegation.application.port.out.ApprovalScaVerifier
import com.openbank.delegation.application.port.out.BusinessSigningRepository
import com.openbank.delegation.application.port.out.MandateDirectory
import com.openbank.delegation.application.port.out.ScaVerdict
import com.openbank.delegation.application.port.out.Transition
import com.openbank.delegation.application.port.out.TransitionContext
import com.openbank.delegation.domain.event.ApprovalCompleted
import com.openbank.delegation.domain.event.ApprovalRejected
import com.openbank.delegation.domain.model.ApprovalKind
import com.openbank.delegation.domain.model.ApprovalRequest
import com.openbank.delegation.domain.model.ApprovalStatus
import com.openbank.delegation.domain.model.MandateAuthority
import com.openbank.delegation.domain.model.RepresentationMandate
import com.openbank.delegation.domain.model.SigningAmount
import com.openbank.delegation.domain.model.SigningPolicyRule
import com.openbank.delegation.infrastructure.signing.JacksonSigningPayloadCodec
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The cap that applies must be the cap that was signed, so one the column cannot keep is refused. */
class TrustedPayeeCapBoundsTest {
    private val now = Instant.parse("2026-12-24T10:00:00Z")
    private val signer = UUID.randomUUID()

    @Test
    fun `a proposed cap the column cannot keep is refused before anything is read`() {
        val service = service(mockk())
        UNSTORABLE.forEach { cap ->
            assertThatThrownBy {
                runBlocking {
                    service.proposePolicy(
                        UUID.randomUUID(),
                        signer,
                        listOf(SigningPolicyRule(requiredSignatures = 1)),
                        SigningAmount(BigDecimal(cap), "CZK"),
                    )
                }
            }.`as`(cap)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageStartingWith("trustedPayeeCap must have at most")
        }
    }

    @Test
    fun `a pending change with such a cap is rejected at the last signature and not applied`() {
        UNSTORABLE.forEach { cap ->
            val done = signLast(cap)
            assertThat(done.change).`as`(cap).isNull()
            assertThat(done.next.status).`as`(cap).isEqualTo(ApprovalStatus.REJECTED)
            assertThat(done.next.rejection?.reason).`as`(cap).isEqualTo("TRUSTED_PAYEE_CAP_OUT_OF_RANGE")
            assertThat(done.events.map { it.eventType }).`as`(cap)
                .contains(ApprovalRejected.EVENT_TYPE)
                .doesNotContain(ApprovalCompleted.EVENT_TYPE)
        }
    }

    @Test
    fun `a pending change with a cap the column keeps is applied with the signed value`() {
        listOf("0", "0.0001", "50000.500000", "999999999999999.9999", "100000000000000").forEach { cap ->
            val done = signLast(cap)
            assertThat(done.next.status).`as`(cap).isEqualTo(ApprovalStatus.APPROVED)
            val applied = done.change as AppliedChange.ReplacePolicy
            assertThat(applied.policy.trustedPayeeCap?.amount).`as`(cap).isEqualByComparingTo(cap)
        }
    }

    /** One missing signature of a policy change that was proposed before the cap was bounded. */
    private fun signLast(cap: String): Transition {
        val pending = ApprovalRequest(
            id = UUID.randomUUID(),
            entityPartyId = UUID.randomUUID(),
            kind = ApprovalKind.POLICY_CHANGE,
            payload = """{"change":"POLICY","rules":[{"requiredSignatures":1}],""" +
                """"trustedPayeeCap":{"amount":"$cap","currency":"CZK"}}""",
            payloadSha256 = "0".repeat(64),
            summary = null,
            policyVersion = 3,
            required = 1,
            eligibleSignerIds = setOf(signer),
            mustIncludeGroupId = null,
            mustIncludeSignerIds = emptySet(),
            initiatorPartyId = UUID.randomUUID(),
            signatures = emptyList(),
            status = ApprovalStatus.PENDING,
            rejection = null,
            expiresAt = now.plusSeconds(60),
            createdAt = now.minusSeconds(60),
        )
        lateinit var done: Transition
        val repository = mockk<BusinessSigningRepository>()
        coEvery { repository.find(pending.entityPartyId, pending.id) } returns pending
        coEvery { repository.transition(pending.entityPartyId, pending.id, any()) } answers {
            done = thirdArg<(ApprovalRequest, TransitionContext) -> Transition>()(pending, TransitionContext(3))
            done.next
        }
        runBlocking { service(repository).sign(pending.entityPartyId, pending.id, signer, UUID.randomUUID()) }
        return done
    }

    private fun service(repository: BusinessSigningRepository): BusinessSigningService {
        val mandates = mockk<MandateDirectory>()
        coEvery { mandates.activeMandates(any()) } returns
            listOf(RepresentationMandate(signer, MandateAuthority.SOLE, 1))
        val sca = mockk<ApprovalScaVerifier>()
        coEvery { sca.consumeApprovalChallenge(any(), any(), any()) } returns ScaVerdict.VERIFIED
        return BusinessSigningService(
            repository,
            mandates,
            sca,
            JacksonSigningPayloadCodec(ObjectMapper()),
            Clock.fixed(now, ZoneOffset.UTC),
        )
    }

    private companion object {
        /** One integer digit too many, then one decimal place too many. */
        val UNSTORABLE = listOf("1000000000000000", "0.00001", "999999999999999.99999")
    }
}
