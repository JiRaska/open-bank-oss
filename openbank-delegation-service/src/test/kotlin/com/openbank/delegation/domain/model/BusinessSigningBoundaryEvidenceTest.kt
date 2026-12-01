// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class BusinessSigningBoundaryEvidenceTest {
    private val entity = UUID.fromString("00000000-0000-0000-0000-000000000721")
    private val initiator = UUID.fromString("00000000-0000-0000-0000-000000000722")
    private val director = UUID.fromString("00000000-0000-0000-0000-000000000723")
    private val other = UUID.fromString("00000000-0000-0000-0000-000000000724")
    private val now = Instant.parse("2026-11-29T12:00:00Z")

    private fun request(
        required: Int = 2,
        signatures: List<ApprovalSignature> = emptyList(),
        mustIncludeGroupId: String? = "directors",
        mustIncludeSignerIds: Set<UUID> = setOf(director),
    ) = ApprovalRequest(
        id = UUID.fromString("00000000-0000-0000-0000-000000000725"),
        entityPartyId = entity,
        kind = ApprovalKind.PAYMENT,
        payload = "payment-42",
        payloadSha256 = "a".repeat(64),
        summary = null,
        policyVersion = 3,
        required = required,
        eligibleSignerIds = setOf(initiator, director, other),
        mustIncludeGroupId = mustIncludeGroupId,
        mustIncludeSignerIds = mustIncludeSignerIds,
        initiatorPartyId = initiator,
        signatures = signatures,
        status = ApprovalStatus.PENDING,
        rejection = null,
        expiresAt = now.plusSeconds(60),
        createdAt = now,
    )

    private fun signature(partyId: UUID) = ApprovalSignature(partyId, UUID.randomUUID(), now)

    @Test
    fun `unbounded rule with no currency restriction accepts a foreign currency`() {
        val rule = SigningPolicyRule(requiredSignatures = 1)

        assertThat(rule.matches(SigningAmount(BigDecimal("250.00"), "EUR"))).isTrue()
        assertThat(rule.copy(currency = "CZK").matches(SigningAmount(BigDecimal("250.00"), "EUR"))).isFalse()
    }

    @Test
    fun `derived evaluation retains its register provenance and SOLE-only derivation needs one signer`() {
        val derived = SigningPolicy.derived(
            entity,
            listOf(RepresentationMandate(initiator, MandateAuthority.SOLE, 99)),
        )

        val evaluation = SigningPolicyEvaluator.evaluateAdministrative(
            derived,
            setOf(initiator),
            emptyMap(),
        )

        assertThat(derived.rules.single().requiredSignatures).isEqualTo(1)
        assertThat(evaluation.required).isEqualTo(1)
        assertThat(evaluation.derivedFromRegister).isTrue()
        assertThat(evaluation.policyVersion).isZero()
        assertThat(evaluation.ruleIndex).isZero()
    }

    @Test
    fun `strictest-rule tie keeps the first configured rule and its group constraint`() {
        val first = SigningPolicyRule(requiredSignatures = 2, mustIncludeGroupId = "first")
        val second = SigningPolicyRule(requiredSignatures = 2, mustIncludeGroupId = "second")
        val policy = SigningPolicy(entity, version = 8, rules = listOf(first, second))
        val groups = mapOf(
            "first" to SignerGroup("first", entity, "First", setOf(director)),
            "second" to SignerGroup("second", entity, "Second", setOf(other)),
        )

        val evaluation = SigningPolicyEvaluator.evaluateAdministrative(policy, setOf(director, other), groups)

        assertThat(policy.strictestRule()).isSameAs(first)
        assertThat(evaluation.ruleIndex).isZero()
        assertThat(evaluation.mustIncludeGroupId).isEqualTo("first")
        assertThat(evaluation.mustIncludeSignerIds).containsExactly(director)
    }

    @Test
    fun `signer group and IBAN boundaries retain their canonical forms`() {
        val atLimit = SignerGroup("a".repeat(64), entity, "n".repeat(120), setOf(director))

        assertThat(atLimit.id).hasSize(64)
        assertThat(atLimit.name).hasSize(120)
        assertThat(atLimit.entityPartyId).isEqualTo(entity)
        assertThat(atLimit.memberPartyIds).containsExactly(director)
        assertThatThrownBy { atLimit.copy(id = "a".repeat(65)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { atLimit.copy(name = "n".repeat(121)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { atLimit.copy(memberPartyIds = emptySet()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(Iban.normalize(" cz65 0800\n000019 2000145399 "))
            .isEqualTo("CZ6508000000192000145399")
        assertThatThrownBy { Iban.normalize("not-an-iban") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `satisfied requires the exact count and a mandatory-group signature`() {
        val withoutDirector = request(signatures = listOf(signature(initiator), signature(other)))
        val withDirector = request(signatures = listOf(signature(initiator), signature(director)))
        val oneOnly = request(signatures = listOf(signature(director)))

        assertThat(withoutDirector.collected).isEqualTo(2)
        assertThat(withoutDirector.satisfied).isFalse()
        assertThat(withDirector.satisfied).isTrue()
        assertThat(oneOnly.satisfied).isFalse()
        assertThat(oneOnly.copy(required = 1).satisfied).isTrue()
        assertThat(oneOnly.copy(required = 1, mustIncludeGroupId = null).satisfied).isTrue()
        assertThat(withDirector.mustIncludeGroupId).isEqualTo("directors")
        assertThat(withDirector.mustIncludeSignerIds).containsExactly(director)
    }

    @Test
    fun `signing at the expiry instant is refused rather than accepted`() {
        assertThatThrownBy { request().sign(director, UUID.randomUUID(), now.plusSeconds(60)) }
            .isInstanceOfSatisfying(SignatureRefusedException::class.java) {
                assertThat(it.refusal).isEqualTo(SignatureRefusal.EXPIRED)
            }
        assertThat(request().isExpiredAt(now.plusSeconds(59))).isFalse()
        assertThat(request().isExpiredAt(now.plusSeconds(60))).isTrue()
    }
}
