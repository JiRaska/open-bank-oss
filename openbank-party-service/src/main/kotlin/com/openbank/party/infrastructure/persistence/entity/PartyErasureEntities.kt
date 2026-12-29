// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import java.io.Serializable
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "party_erasure_holds")
class PartyErasureHoldEntity {
    @Id
    @Column(name = "hold_id")
    lateinit var holdId: UUID

    @Column(name = "party_id", nullable = false)
    lateinit var partyId: UUID

    @Column(nullable = false)
    lateinit var reason: String

    @Column(nullable = false)
    lateinit var reference: String

    @Column(name = "placed_by", nullable = false)
    lateinit var placedBy: String

    @Column(name = "placed_at", nullable = false)
    lateinit var placedAt: Instant

    @Column(name = "released_by")
    var releasedBy: String? = null

    @Column(name = "released_at")
    var releasedAt: Instant? = null
}

@Entity
@Table(name = "party_erasure_requests")
class PartyErasureRequestEntity {
    @Id
    @Column(name = "party_id")
    lateinit var partyId: UUID

    @Column(name = "erased_at", nullable = false)
    lateinit var erasedAt: Instant

    @Column(name = "expected_services", nullable = false)
    lateinit var expectedServices: String
}

data class PartyErasureOutcomeId(
    var partyId: UUID? = null,
    var service: String? = null,
    var erasedAt: Instant? = null,
) : Serializable {
    private companion object {
        const val serialVersionUID = 1L
    }
}

@Entity
@IdClass(PartyErasureOutcomeId::class)
@Table(name = "party_erasure_outcomes")
class PartyErasureOutcomeEntity {
    @Id
    @Column(name = "party_id")
    lateinit var partyId: UUID

    @Id
    lateinit var service: String

    @Id
    @Column(name = "erased_at", nullable = false)
    lateinit var erasedAt: Instant

    @Column(name = "reported_at", nullable = false)
    lateinit var reportedAt: Instant

    @Column(name = "pending_decision", nullable = false)
    var pendingDecision: Boolean = false

    /** The report in its wire form, so what was stored is exactly what the service said. */
    @Column(nullable = false)
    lateinit var items: String
}
