// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.persistence.entity

import io.quarkus.hibernate.reactive.panache.kotlin.PanacheEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "sepa_payments")
class SepaPaymentEntity : PanacheEntity() {
    @Column(name = "payment_id", nullable = false, unique = true)
    lateinit var paymentId: UUID

    @Column(name = "idempotency_key", nullable = false, unique = true)
    lateinit var idempotencyKey: String

    @Column(name = "payment_type", nullable = false)
    lateinit var paymentType: String

    @Column(name = "status", nullable = false)
    lateinit var status: String

    @Column(name = "debtor_account_id", nullable = false)
    lateinit var debtorAccountId: UUID

    @Column(name = "debtor_iban", nullable = false)
    lateinit var debtorIban: String

    @Column(name = "debtor_name", nullable = false)
    lateinit var debtorName: String

    @Column(name = "creditor_iban", nullable = false)
    lateinit var creditorIban: String

    @Column(name = "creditor_name", nullable = false)
    lateinit var creditorName: String

    @Column(name = "creditor_bic")
    var creditorBic: String? = null

    @Column(name = "amount", nullable = false, precision = 20, scale = 6)
    lateinit var amount: BigDecimal

    @Column(name = "currency", nullable = false, length = 3)
    lateinit var currency: String

    @Column(name = "remittance_info")
    var remittanceInfo: String? = null

    @Column(name = "end_to_end_id", nullable = false)
    lateinit var endToEndId: String

    @Column(name = "reject_reason")
    var rejectReason: String? = null

    @Column(name = "reject_detail")
    var rejectDetail: String? = null

    @Column(name = "submitted_at")
    var submittedAt: Instant? = null

    @Column(name = "completed_at")
    var completedAt: Instant? = null

    @Column(name = "transaction_id")
    var transactionId: java.util.UUID? = null

    /** #10916: request fingerprint the payment was created under; null for rows predating V12. */
    @Column(name = "request_hash", length = 64)
    var requestHash: String? = null

    // ADR-0400 D7 — agent-origin reference; immutable once written (V15 trigger).
    @Column(name = "origin_channel", length = 32, updatable = false)
    var originChannel: String? = null

    @Column(name = "origin_proposal_id", updatable = false)
    var originProposalId: java.util.UUID? = null

    @Column(name = "origin_mcp_client_id", length = 255, updatable = false)
    var originMcpClientId: String? = null

    @Column(name = "origin_mandate_id", updatable = false)
    var originMandateId: java.util.UUID? = null

    @Column(name = "origin_mandate_revision", updatable = false)
    var originMandateRevision: Long? = null

    // The creator of the payment; immutable once written (V20 trigger).
    @Column(name = "initiated_by_account", length = 255, updatable = false)
    var initiatedByAccount: String? = null

    @Column(name = "initiator_person_id", length = 255, updatable = false)
    var initiatorPersonId: String? = null

    @Column(name = "created_at", nullable = false)
    lateinit var createdAt: Instant

    @Column(name = "updated_at", nullable = false)
    lateinit var updatedAt: Instant

    @Column(name = "aggregate_revision", nullable = false)
    var revision: Long = 0

    @Column(name = "return_original_transaction_id")
    var returnOriginalTransactionId: UUID? = null

    @Column(name = "return_first_received_at")
    var returnFirstReceivedAt: Instant? = null

    @Column(name = "return_reason_code")
    var returnReasonCode: String? = null

    @Column(name = "return_actor_id")
    var returnActorId: String? = null

    @Column(name = "return_actor_type")
    var returnActorType: String? = null

    @Column(name = "return_correlation_id")
    var returnCorrelationId: String? = null

    @Column(name = "return_unresolved_cause")
    var returnUnresolvedCause: String? = null

    @Column(name = "return_resolved_at")
    var returnResolvedAt: Instant? = null

    @Column(name = "return_reversal_transaction_id")
    var returnReversalTransactionId: UUID? = null

    @Column(name = "booking_first_due_at")
    var bookingFirstDueAt: Instant? = null

    @Column(name = "booking_proven_at")
    var bookingProvenAt: Instant? = null

    @Column(name = "booking_transaction_id")
    var bookingTransactionId: UUID? = null

    // Constructor default applies only to new inserts; migration deliberately has no DEFAULT.
    @Column(name = "booking_clock_covered")
    var bookingClockCovered: Boolean? = true

    // #19423: the hand-over to the scheme. Null tracked means a release without the marker validated it.
    @Column(name = "scheme_dispatched_at")
    var schemeDispatchedAt: Instant? = null

    @Column(name = "scheme_verdict", length = 16)
    var schemeVerdict: String? = null

    @Column(name = "scheme_reason_code", length = 35)
    var schemeReasonCode: String? = null

    @Column(name = "scheme_dispatch_tracked")
    var schemeDispatchTracked: Boolean? = null

    /** ADR-0374 D3: when the payment was HELD; the 48 hours of the hold count from here. */
    @Column(name = "held_at")
    var heldAt: Instant? = null
}
