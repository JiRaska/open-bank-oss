// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.StatutoryDelegationRuleReader
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Immutable reservation resolved by the bank for the next individual signer only. */
internal data class AssignmentStep(
    val document: UUID,
    val originalSha256: String,
    val agreementBinding: String,
    val challenge: UUID,
) {
    override fun toString() = "assignment-step"
}

/** Retained bank decision for one assignment. Never populated from the signer's request. */
internal class RetainedAssignmentAuthority(
    val business: UUID,
    val ceremony: UUID,
    val operationBinding: String,
    val revision: UUID,
    rule: StatutoryDelegationRule,
    signers: List<UUID>,
    approvedPrefix: List<UUID>,
    val validUntil: Instant,
    val step: AssignmentStep? = null,
) {
    // A grant can span an asynchronous KYB read. Directory adapters may reuse their buffers.
    val rule = rule.copy(
        mandatesByRepresentative = rule.mandatesByRepresentative.toMap(),
        officeSlotsByRepresentative = rule.officeSlotsByRepresentative.mapValues { it.value.toSet() },
    )
    val signers = signers.toList()
    val approvedPrefix = approvedPrefix.toList()

    fun sameDecision(other: RetainedAssignmentAuthority): Boolean = business == other.business &&
        ceremony == other.ceremony &&
        operationBinding == other.operationBinding &&
        revision == other.revision &&
        rule == other.rule &&
        signers == other.signers &&
        approvedPrefix == other.approvedPrefix &&
        validUntil == other.validUntil &&
        step == other.step

    override fun toString() = "assignment-authority"
}

/** A product-specific grant is required even if Party and KYB confirm statutory representation. */
internal fun interface LiveReceivablesGrant {
    suspend fun retainedFor(business: UUID, ceremony: UUID): RetainedAssignmentAuthority?
}

internal class JointAssignmentAuthority(
    private val grants: LiveReceivablesGrant,
    private val rules: StatutoryDelegationRuleReader,
    private val clock: Clock,
) {
    /** The caller supplies the independent, bank-retained document and device reservation. */
    suspend fun forSigning(
        actor: UUID,
        company: UUID,
        ceremony: UUID,
        binding: String,
        expected: AssignmentStep,
    ): RetainedAssignmentAuthority? {
        val retained = current(actor, company, ceremony, binding) ?: return null
        return retained.takeIf {
            it.step == expected &&
                DIGEST.matches(expected.originalSha256) &&
                DIGEST.matches(expected.agreementBinding) &&
                expected.agreementBinding != binding &&
                expected.challenge != expected.document &&
                setOf(expected.challenge, expected.document).none { id ->
                    id in setOf(UUID(0, 0), actor, company, ceremony, retained.revision)
                }
        }
    }

    suspend fun current(actor: UUID, company: UUID, ceremony: UUID, binding: String): RetainedAssignmentAuthority? {
        val grant = grants.retainedFor(company, ceremony) ?: return null
        if (!grant.matches(actor, company, ceremony, binding)) return null
        val live = rules.current(company) ?: return null
        // A revocation or a concurrent signature can arrive during the directory lookup.
        // Re-read the product decision from its owner before any new SCA authorization.
        val checked = grants.retainedFor(company, ceremony) ?: return null
        if (!grant.sameDecision(checked)) return null
        val now = clock.instant()
        if (live != grant.rule || now >= grant.validUntil || live.validTo?.let { now >= it } == true) return null
        return grant.takeIf { live.satisfiedBy(it.signers.toSet()) }
    }

    private fun RetainedAssignmentAuthority.matches(actor: UUID, company: UUID, id: UUID, binding: String): Boolean {
        val unique = signers.toSet()
        return business == company &&
            rule.principalPartyId == company &&
            id == ceremony &&
            operationBinding == binding &&
            DIGEST.matches(binding) &&
            signers.size == unique.size &&
            signers.size <= MAX_SIGNERS &&
            UUID(0, 0) !in unique &&
            UUID(0, 0) !in rule.mandatesByRepresentative.values &&
            UUID(0, 0) !in setOf(company, id, revision, rule.caseId, rule.attestationId) &&
            approvedPrefix == signers.take(approvedPrefix.size) &&
            signers.getOrNull(approvedPrefix.size) == actor
    }

    private companion object {
        const val MAX_SIGNERS = 16
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}
