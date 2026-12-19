// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.persistence.entity

import com.openbank.libs.persistence.outbox.PanacheClaimFencedOutboxEntityV2
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.util.UUID

@Entity
@Table(name = "domestic_payment_outbox")
class DomesticPaymentOutboxEntity : PanacheClaimFencedOutboxEntityV2() {
    /** Internal evidence for approval reconciliation; never part of the published event. */
    @Column(name = "consumed_approval_id")
    var consumedApprovalId: UUID? = null
}
