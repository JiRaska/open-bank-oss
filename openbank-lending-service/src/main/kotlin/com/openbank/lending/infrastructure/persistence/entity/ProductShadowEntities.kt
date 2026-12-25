// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.entity

import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** ADR-0352 phase 3 (V40): one repayment decision queued for the product-IR shadow. */
@Entity
@Table(name = "lending_product_shadow_input")
class ProductShadowInputEntity : PanacheEntityBase() {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    var id: UUID = Ids.newId()

    @Column(name = "loan_id", columnDefinition = "uuid")
    lateinit var loanId: UUID

    @Column(name = "repayment_id", columnDefinition = "uuid")
    var repaymentId: UUID? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "source", length = 16)
    lateinit var source: RepaymentSource

    /** A ProductIrState; null = the loan's IR identity is unknown. */
    @Column(name = "ir_state", length = 16)
    var irState: String? = null

    @Column(name = "ir_product_code", length = 128)
    var irProductCode: String? = null

    @Column(name = "ir_revision_id", columnDefinition = "uuid")
    var irRevisionId: UUID? = null

    @Column(name = "ir_revision_number")
    var irRevisionNumber: Long? = null

    @Column(name = "ir_version")
    var irVersion: Int? = null

    @Column(name = "ir_revision_hash", length = 64)
    var irRevisionHash: String? = null

    @Column(name = "business_date")
    lateinit var businessDate: LocalDate

    @Column(name = "currency", length = 3)
    lateinit var currency: String

    @Column(name = "legacy_refused")
    var legacyRefused: Boolean = false

    // The amounts: null once erased.
    @Column(name = "amount", precision = 22, scale = 4)
    var amount: BigDecimal? = null

    @Column(name = "due_fees", precision = 22, scale = 4)
    var dueFees: BigDecimal? = null

    @Column(name = "due_penalty", precision = 22, scale = 4)
    var duePenalty: BigDecimal? = null

    @Column(name = "due_interest", precision = 22, scale = 4)
    var dueInterest: BigDecimal? = null

    @Column(name = "due_principal", precision = 22, scale = 4)
    var duePrincipal: BigDecimal? = null

    @Column(name = "paid_fees", precision = 22, scale = 4)
    var paidFees: BigDecimal? = null

    @Column(name = "paid_penalty", precision = 22, scale = 4)
    var paidPenalty: BigDecimal? = null

    @Column(name = "paid_interest", precision = 22, scale = 4)
    var paidInterest: BigDecimal? = null

    @Column(name = "paid_principal", precision = 22, scale = 4)
    var paidPrincipal: BigDecimal? = null

    @Column(name = "status", length = 16)
    lateinit var status: String

    @Column(name = "attempts")
    var attempts: Int = 0

    @Column(name = "next_attempt_at")
    lateinit var nextAttemptAt: Instant

    @Column(name = "claimed_at")
    var claimedAt: Instant? = null

    @Column(name = "claim_token", columnDefinition = "uuid")
    var claimToken: UUID? = null

    @Column(name = "outcome", length = 64)
    var outcome: String? = null

    @Column(name = "rule_id")
    var ruleId: String? = null

    @Column(name = "diverged_components")
    var divergedComponents: String? = null

    @Column(name = "created_at")
    lateinit var createdAt: Instant

    @Column(name = "completed_at")
    var completedAt: Instant? = null
}

/** ADR-0352 §6 (V40): lending's immutable copy of a verified product IR and its signatures. */
@Entity
@Table(name = "lending_product_revision_ir")
class ProductRevisionIrEntity : PanacheEntityBase() {
    @Id
    @Column(name = "revision_id", columnDefinition = "uuid")
    lateinit var revisionId: UUID

    @Column(name = "product_code", length = 128)
    lateinit var productCode: String

    @Column(name = "revision_number")
    var revisionNumber: Long = 0

    @Column(name = "ir_version")
    var irVersion: Int = 0

    @Column(name = "revision_hash", length = 64)
    lateinit var revisionHash: String

    @Column(name = "ir_json")
    lateinit var irJson: String

    @Column(name = "key_id")
    lateinit var keyId: String

    @Column(name = "algorithm")
    lateinit var algorithm: String

    @Column(name = "signature")
    lateinit var signature: String

    @Column(name = "ml_dsa_key_id")
    var mlDsaKeyId: String? = null

    @Column(name = "ml_dsa_signature")
    var mlDsaSignature: String? = null

    @Column(name = "fetched_at")
    lateinit var fetchedAt: Instant
}
