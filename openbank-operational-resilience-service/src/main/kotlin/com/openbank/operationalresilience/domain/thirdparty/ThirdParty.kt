// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.thirdparty

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.StaffIdentity
import java.time.Instant
import java.util.UUID

/** Identifier semantics are scoped by jurisdiction and scheme; null means not yet established. */
data class ExternalIdentifier(val jurisdiction: String, val scheme: String, val value: String) {
    init {
        require(jurisdiction.isNotBlank() && scheme.isNotBlank() && value.isNotBlank())
    }
}

data class Validity(val from: Instant, val until: Instant?) {
    init {
        require(until == null || until > from)
    }
    fun contains(at: Instant): Boolean = at >= from && (until == null || at < until)
    fun overlaps(other: Validity): Boolean = (until == null || other.from < until) &&
        (other.until == null || from < other.until)
}

/** A missing parent, identifier, or Party Service link is an unknown value, not a match. */
data class ProviderRevision(
    val providerId: UUID,
    val revision: Long,
    val legalName: String,
    val partyId: UUID?,
    val parentProviderId: UUID?,
    val identifiers: Set<ExternalIdentifier>,
    val aliases: Set<String>,
    val validity: Validity,
    val evidenceReference: String,
) {
    init {
        require(revision > 0 && legalName.isNotBlank() && evidenceReference.isNotBlank())
        require(parentProviderId != providerId) { "A provider cannot be its own parent" }
        require(aliases.none { it.isBlank() })
    }
}

enum class ServiceKind { ICT, NON_ICT, UNKNOWN }
enum class OutsourcingClassification { OUTSOURCING, NOT_OUTSOURCING, UNKNOWN }
enum class IntraGroupClassification { INTRA_GROUP, EXTERNAL, UNKNOWN }
enum class ArrangementState { DRAFT, SUBMITTED, APPROVED, ACTIVE, TERMINATED }

data class ArrangementScope(val entityId: String, val establishmentId: String) {
    init {
        require(entityId.isNotBlank() && establishmentId.isNotBlank())
    }
}

/** Classifications are separate axes and never inferred from provider identity or geography. */
data class ArrangementRevision(
    val arrangementId: UUID,
    val revision: Long,
    val scope: ArrangementScope,
    val contractingEntityId: String,
    val providerId: UUID,
    val serviceDescription: String,
    val serviceKind: ServiceKind,
    val outsourcing: OutsourcingClassification,
    val intraGroup: IntraGroupClassification,
    val ownerPersonId: String,
    val validity: Validity,
    val evidenceReference: String,
    val state: ArrangementState = ArrangementState.DRAFT,
    val submittedByPersonId: String? = null,
    val submittedAccount: String? = null,
    val approvedByPersonId: String? = null,
    val approvedAccount: String? = null,
) {
    init {
        require(revision > 0 && contractingEntityId.isNotBlank() && serviceDescription.isNotBlank())
        require(ownerPersonId.isNotBlank() && evidenceReference.isNotBlank())
        require(
            state == ArrangementState.DRAFT ||
                (!submittedByPersonId.isNullOrBlank() && !submittedAccount.isNullOrBlank()),
        )
        require(state != ArrangementState.DRAFT || (submittedByPersonId == null && submittedAccount == null))
        if (state == ArrangementState.APPROVED ||
            state == ArrangementState.ACTIVE ||
            state == ArrangementState.TERMINATED
        ) {
            require(
                !approvedByPersonId.isNullOrBlank() &&
                    !approvedAccount.isNullOrBlank() &&
                    approvedByPersonId != submittedByPersonId,
            )
            require(
                serviceKind != ServiceKind.UNKNOWN &&
                    outsourcing != OutsourcingClassification.UNKNOWN &&
                    intraGroup != IntraGroupClassification.UNKNOWN,
            ) { "Classification requires review" }
        } else {
            require(approvedByPersonId == null && approvedAccount == null)
        }
    }

    fun submit(actor: StaffIdentity): ArrangementRevision {
        if (state != ArrangementState.DRAFT) throw Conflict("Only a draft can be submitted")
        val person = actor.person ?: throw AccessDenied()
        require(actor.account.isNotBlank())
        return copy(state = ArrangementState.SUBMITTED, submittedByPersonId = person, submittedAccount = actor.account)
    }

    @Suppress("ThrowsCount") // Invalid state, identity and maker/checker conflicts differ.
    fun approve(actor: StaffIdentity): ArrangementRevision {
        if (state != ArrangementState.SUBMITTED) throw Conflict("Only a submitted arrangement can be approved")
        val person = actor.person?.takeIf { actor.strongAuth && actor.account.isNotBlank() } ?: throw AccessDenied()
        if (person == submittedByPersonId) throw Conflict("Maker and checker must differ")
        require(
            serviceKind != ServiceKind.UNKNOWN &&
                outsourcing != OutsourcingClassification.UNKNOWN &&
                intraGroup != IntraGroupClassification.UNKNOWN,
        ) { "Classification requires review" }
        return copy(state = ArrangementState.APPROVED, approvedByPersonId = person, approvedAccount = actor.account)
    }

    fun activate(actor: StaffIdentity): ArrangementRevision {
        requireStrongIdentity(actor)
        if (state != ArrangementState.APPROVED) throw Conflict("Only an approved arrangement can be activated")
        return copy(state = ArrangementState.ACTIVE)
    }

    fun terminate(actor: StaffIdentity): ArrangementRevision {
        requireStrongIdentity(actor)
        if (state != ArrangementState.ACTIVE) throw Conflict("Only an active arrangement can be terminated")
        return copy(state = ArrangementState.TERMINATED)
    }

    private fun requireStrongIdentity(actor: StaffIdentity) {
        if (actor.person == null || !actor.strongAuth || actor.account.isBlank()) throw AccessDenied()
    }
}

/** Exact identity collisions are candidates for review, not automatic record merges. */
fun findIdentityCollisions(candidate: ProviderRevision, providers: Collection<ProviderRevision>): Set<UUID> =
    providers.asSequence().filter { it.providerId != candidate.providerId && it.validity.overlaps(candidate.validity) }
        .filter { existing -> existing.identifiers.any { it in candidate.identifiers } }
        .map { it.providerId }.toSet()
