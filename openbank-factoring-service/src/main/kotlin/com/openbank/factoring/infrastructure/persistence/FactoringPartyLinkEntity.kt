// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Immutable
import java.time.Instant
import java.util.UUID

/** An attested relationship from onboarding. Free-form seller labels never participate in this join. */
@Entity
@Immutable
@Table(name = "factoring_party_links")
class FactoringPartyLinkEntity(
    @Id @Column(name = "party_id") var partyId: UUID,
    @Column(name = "evidence_id") var evidenceId: UUID,
    @Column(name = "evidence_version") var evidenceVersion: Long,
    @Column(name = "facility_id") var facilityId: String?,
    @Column(name = "debtor_ico") var debtorIco: String?,
    @Column(name = "verified_at") var verifiedAt: Instant,
    @Column(name = "valid_until") var validUntil: Instant,
) {
    fun isCurrent(now: Instant): Boolean = !verifiedAt.isAfter(now) && now < validUntil
}
