// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.persistence.entity

import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One unauthorised-payment refund per dispute (V31). */
@Entity
@Table(name = "dispute_refunds")
class DisputeRefundEntity : PanacheEntityBase {
    @Id
    @Column(name = "dispute_id")
    var disputeId: UUID = UUID(0, 0)

    @Column(name = "original_transaction_id", nullable = false, updatable = false)
    var originalTransactionId: UUID = UUID(0, 0)

    @Column(name = "account_id", nullable = false, updatable = false)
    var accountId: UUID = UUID(0, 0)

    @Column(name = "full_refund", nullable = false, updatable = false)
    var fullRefund: Boolean = false

    @Column(name = "amount", nullable = false, updatable = false)
    var amount: BigDecimal = BigDecimal.ZERO

    @Column(name = "currency_code", nullable = false, updatable = false)
    var currencyCode: String = ""

    @Column(name = "due_date", nullable = false, updatable = false)
    var dueDate: LocalDate = LocalDate.EPOCH

    @Column(name = "maker_id", updatable = false)
    var makerId: String? = null

    @Column(name = "checker_id", updatable = false)
    var checkerId: String? = null

    @Column(name = "status", nullable = false)
    var status: String = ""

    @Column(name = "refusal_reason")
    var refusalReason: String? = null

    @Column(name = "refund_transaction_id")
    var refundTransactionId: UUID? = null

    @Column(name = "received_at", nullable = false, updatable = false)
    var receivedAt: Instant = Instant.EPOCH

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.EPOCH
}
