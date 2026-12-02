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

class BusinessSigningEvidenceTest {
    private val entity = UUID.fromString("00000000-0000-0000-0000-000000000601")
    private val initiator = UUID.fromString("00000000-0000-0000-0000-000000000602")
    private val approver = UUID.fromString("00000000-0000-0000-0000-000000000603")
    private val outsider = UUID.fromString("00000000-0000-0000-0000-000000000604")
    private val now = Instant.parse("2026-11-29T10:00:00Z")

    private fun amount(value: String, currency: String = "CZK") = SigningAmount(BigDecimal(value), currency)

    private fun payment(value: String, currency: String = "CZK") = PaymentFacts(
        amount = amount(value, currency),
        creditorIban = "CZ6508000000192000145399",
        rail = "DOMESTIC",
    )

    private val bandedPolicy = SigningPolicy(
        entityPartyId = entity,
        version = 7,
        rules = listOf(
            SigningPolicyRule(
                minAmount = amount("100"),
                maxAmount = amount("500"),
                currency = "CZK",
                requiredSignatures = 1,
            ),
            SigningPolicyRule(requiredSignatures = 3, mustIncludeGroupId = "directors"),
        ),
        trustedPayeeCap = amount("1000"),
        updatedAt = now,
        updatedByApprovalId = UUID.fromString("00000000-0000-0000-0000-000000000605"),
    )

    private val groups = mapOf(
        "directors" to SignerGroup("directors", entity, "Board members", setOf(initiator)),
    )

    private fun request(
        status: ApprovalStatus = ApprovalStatus.PENDING,
        eligible: Set<UUID> = setOf(initiator, approver),
    ) = ApprovalRequest(
        id = UUID.fromString("00000000-0000-0000-0000-000000000606"),
        entityPartyId = entity,
        kind = ApprovalKind.POLICY_CHANGE,
        payload = """{"version":8}""",
        payloadSha256 = "a".repeat(64),
        summary = "Require three directors",
        policyVersion = 7,
        required = 2,
        eligibleSignerIds = eligible,
        mustIncludeGroupId = "directors",
        mustIncludeSignerIds = setOf(initiator),
        initiatorPartyId = initiator,
        signatures = emptyList(),
        status = status,
        rejection = null,
        expiresAt = now.plusSeconds(3600),
        createdAt = now,
    )

    @Test
    fun `amount bands include both boundaries and never convert currencies`() {
        val rule = bandedPolicy.rules.first()

        assertThat(rule.matches(amount("100"))).isTrue()
        assertThat(rule.matches(amount("500"))).isTrue()
        assertThat(rule.matches(amount("99.99"))).isFalse()
        assertThat(rule.matches(amount("500.01"))).isFalse()
        assertThat(rule.matches(amount("250", "EUR"))).isFalse()
        assertThat(rule.copy(currency = null).matches(amount("250", "EUR"))).isFalse()
        assertThat(rule.copy(minAmount = null, currency = null).matches(amount("250", "EUR"))).isFalse()
        assertThat(rule.copy(maxAmount = null).matches(amount("500.01"))).isTrue()
        assertThat(rule.currency).isEqualTo("CZK")
        assertThat(rule.minAmount).isEqualTo(amount("100"))
        assertThat(rule.maxAmount).isEqualTo(amount("500"))
    }

    @Test
    fun `signature and policy cardinalities fail closed outside declared limits`() {
        assertThat(SigningPolicyRule(requiredSignatures = 1).requiredSignatures).isEqualTo(1)
        assertThat(SigningPolicyRule(requiredSignatures = 10).requiredSignatures).isEqualTo(10)
        assertThatThrownBy { SigningPolicyRule(requiredSignatures = 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { SigningPolicyRule(requiredSignatures = 11) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { bandedPolicy.copy(rules = emptyList()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(bandedPolicy.copy(rules = List(20) { SigningPolicyRule(requiredSignatures = 1) }).rules)
            .hasSize(20)
        assertThatThrownBy {
            bandedPolicy.copy(rules = List(21) { SigningPolicyRule(requiredSignatures = 1) })
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { amount("-0.01") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { amount("1", "czk") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(amount("0").amount).isEqualByComparingTo("0")
    }

    @Test
    fun `register derivation conservatively clamps joint mandates`() {
        val empty = SigningPolicy.derived(entity, emptyList())
        val implicitJoint = SigningPolicy.derived(
            entity,
            listOf(RepresentationMandate(initiator, MandateAuthority.JOINT, 1)),
        )
        val excessiveJoint = SigningPolicy.derived(
            entity,
            listOf(RepresentationMandate(initiator, MandateAuthority.JOINT, 99)),
        )

        assertThat(empty.rules.single().requiredSignatures).isEqualTo(1)
        assertThat(implicitJoint.rules.single().requiredSignatures).isEqualTo(2)
        assertThat(excessiveJoint.rules.single().requiredSignatures).isEqualTo(10)
        assertThat(empty.derivedFromRegister).isTrue()
        assertThat(bandedPolicy.derivedFromRegister).isFalse()
        assertThat(bandedPolicy.updatedAt).isEqualTo(now)
        assertThat(bandedPolicy.updatedByApprovalId)
            .isEqualTo(UUID.fromString("00000000-0000-0000-0000-000000000605"))
    }

    @Test
    fun `recurring instructions use per-execution bands and no maximum uses the strictest rule`() {
        val inBand = SigningPolicyEvaluator.evaluateRecurring(
            bandedPolicy,
            setOf(initiator, approver),
            groups,
            amount("500"),
        )
        val unbounded = SigningPolicyEvaluator.evaluateRecurring(
            bandedPolicy,
            setOf(initiator, approver),
            groups,
            null,
        )

        assertThat(inBand.required).isEqualTo(1)
        assertThat(inBand.ruleIndex).isZero()
        assertThat(inBand.policyVersion).isEqualTo(7)
        assertThat(inBand.derivedFromRegister).isFalse()
        assertThat(unbounded.required).isEqualTo(3)
        assertThat(unbounded.ruleIndex).isEqualTo(1)
        assertThat(unbounded.mustIncludeGroupId).isEqualTo("directors")
        assertThat(unbounded.mustIncludeSignerIds).containsExactly(initiator)
        assertThat(unbounded.satisfiable).isFalse()
        assertThat(unbounded.copy(eligibleSignerIds = setOf(initiator, approver, outsider)).satisfiable).isTrue()
    }

    @Test
    fun `trusted-payee exception includes its cap but not another currency`() {
        val trustedIbans = setOf("CZ6508000000192000145399")
        val atCap = SigningPolicyEvaluator.evaluatePayment(
            bandedPolicy,
            setOf(initiator, approver),
            groups,
            trustedIbans,
            payment("1000"),
        )
        val foreignCurrency = SigningPolicyEvaluator.evaluatePayment(
            bandedPolicy,
            setOf(initiator, approver),
            groups,
            trustedIbans,
            payment("1000", "EUR"),
        )

        assertThat(atCap.trusted).isTrue()
        assertThat(atCap.required).isEqualTo(1)
        assertThat(atCap.mustIncludeGroupId).isNull()
        assertThat(foreignCurrency.trusted).isFalse()
        assertThat(foreignCurrency.required).isEqualTo(3)
        assertThat(payment("1").rail).isEqualTo("DOMESTIC")
    }

    @Test
    fun `satisfiability requires both enough distinct signers and the mandatory group`() {
        val enoughWithoutDirector = SigningEvaluation(
            required = 2,
            eligibleSignerIds = setOf(approver, outsider),
            mustIncludeGroupId = "directors",
            mustIncludeSignerIds = setOf(initiator),
            trusted = false,
            ruleIndex = 1,
            policyVersion = 7,
            derivedFromRegister = false,
        )

        assertThat(enoughWithoutDirector.satisfiable).isFalse()
        assertThat(enoughWithoutDirector.copy(mustIncludeGroupId = null).satisfiable).isTrue()
        assertThat(enoughWithoutDirector.copy(required = 3, mustIncludeGroupId = null).satisfiable).isFalse()
    }

    @Test
    fun `administrative change waits for its initiator before a co-signer may sign`() {
        val awaiting = request(status = ApprovalStatus.AWAITING_INITIATOR)

        assertThatThrownBy { awaiting.sign(approver, UUID.randomUUID(), now) }
            .isInstanceOfSatisfying(SignatureRefusedException::class.java) {
                assertThat(it.refusal).isEqualTo(SignatureRefusal.AWAITING_INITIATOR)
            }
        val initiated = awaiting.sign(initiator, UUID.randomUUID(), now)
        assertThat(initiated.status).isEqualTo(ApprovalStatus.PENDING)
        assertThat(initiated.collected).isEqualTo(1)
        assertThat(initiated.signerIds).containsExactly(initiator)
        assertThat(initiated.sign(approver, UUID.randomUUID(), now).status)
            .isEqualTo(ApprovalStatus.APPROVED)
    }

    @Test
    fun `rejection retains its actor reason and time and rejects an outsider`() {
        val rejected = request().reject(initiator, "policy is too permissive", now.plusSeconds(5))

        assertThat(rejected.status).isEqualTo(ApprovalStatus.REJECTED)
        assertThat(rejected.rejection?.partyId).isEqualTo(initiator)
        assertThat(rejected.rejection?.reason).isEqualTo("policy is too permissive")
        assertThat(rejected.rejection?.at).isEqualTo(now.plusSeconds(5))
        assertThatThrownBy { request().reject(outsider, "not authorized", now) }
            .isInstanceOfSatisfying(SignatureRefusedException::class.java) {
                assertThat(it.refusal).isEqualTo(SignatureRefusal.NOT_ELIGIBLE)
            }
        assertThatThrownBy { rejected.reject(approver, "again", now) }
            .isInstanceOfSatisfying(SignatureRefusedException::class.java) {
                assertThat(it.refusal).isEqualTo(SignatureRefusal.NOT_PENDING)
            }
    }

    @Test
    fun `released approval retains signed payload and release evidence`() {
        val signed = request().sign(initiator, UUID.randomUUID(), now)
            .sign(approver, UUID.randomUUID(), now.plusSeconds(1))
        val claimToken = UUID.fromString("00000000-0000-0000-0000-000000000607")
        val released = signed.copy(
            status = ApprovalStatus.RELEASED,
            releasedAt = now.plusSeconds(2),
            releaseRef = "payment-42",
            releaseError = null,
            claimToken = claimToken,
            entityName = "Example Legal s.r.o.",
            initiatorName = "Alice Example",
        )

        assertThat(released.payload).isEqualTo("""{"version":8}""")
        assertThat(released.payloadSha256).isEqualTo("a".repeat(64))
        assertThat(released.policyVersion).isEqualTo(7)
        assertThat(released.required).isEqualTo(2)
        assertThat(released.eligibleSignerIds).containsExactlyInAnyOrder(initiator, approver)
        assertThat(released.signatures).hasSize(2)
        assertThat(released.satisfied).isTrue()
        assertThat(released.releasedAt).isEqualTo(now.plusSeconds(2))
        assertThat(released.releaseRef).isEqualTo("payment-42")
        assertThat(released.releaseError).isNull()
        assertThat(released.claimToken).isEqualTo(claimToken)
        assertThat(released.entityName).isEqualTo("Example Legal s.r.o.")
        assertThat(released.initiatorName).isEqualTo("Alice Example")
    }

    @Test
    fun `releasable instructions and trusted-payee evidence retain their exact meaning`() {
        assertThat(ApprovalKind.entries.filter { it.releasable })
            .containsExactly(ApprovalKind.PAYMENT, ApprovalKind.STANDING_ORDER, ApprovalKind.SDD_MANDATE)
        assertThat(ApprovalKind.entries.filterNot { it.releasable })
            .containsExactly(ApprovalKind.PAYEE_ADD, ApprovalKind.PAYEE_REMOVE, ApprovalKind.POLICY_CHANGE)

        val payee = TrustedPayee(
            id = UUID.fromString("00000000-0000-0000-0000-000000000608"),
            entityPartyId = entity,
            iban = "CZ6508000000192000145399",
            name = "Example Payee",
            bic = "GIBACZPX",
            addedAt = now,
            addedByApprovalId = UUID.fromString("00000000-0000-0000-0000-000000000605"),
            status = TrustedPayeeStatus.ACTIVE,
        )
        assertThat(payee.iban).isEqualTo("CZ6508000000192000145399")
        assertThat(payee.name).isEqualTo("Example Payee")
        assertThat(payee.bic).isEqualTo("GIBACZPX")
        assertThat(payee.status).isEqualTo(TrustedPayeeStatus.ACTIVE)
        assertThat(groups.getValue("directors").id).isEqualTo("directors")
        assertThat(groups.getValue("directors").name).isEqualTo("Board members")
    }
}
