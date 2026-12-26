// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.infrastructure.persistence.entity

import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/**
 * Latest arrears observation for one loan. The loan id is the primary key: there is one current
 * row per loan, not a history. `persist()` on this assigned id is INSERT-only, so the repository
 * finds the row first and `merge`s an update rather than persisting a second copy.
 */
@Entity
@Table(name = "loan_arrears_observation")
class LoanArrearsObservationEntity : PanacheEntityBase() {
    @Id
    @Column(name = "loan_id", nullable = false, updatable = false)
    lateinit var loanId: UUID

    @Column(name = "party_id", nullable = false)
    lateinit var partyId: UUID

    @Column(nullable = false)
    var overdue: Boolean = false

    @Column(name = "observed_at", nullable = false)
    lateinit var observedAt: Instant
}
