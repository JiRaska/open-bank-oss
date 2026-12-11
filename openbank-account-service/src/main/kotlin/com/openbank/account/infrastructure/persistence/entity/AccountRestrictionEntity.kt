// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "account_restriction_projection")
class AccountRestrictionEntity {
    @Id
    @Column(name = "restriction_id", nullable = false, updatable = false)
    lateinit var restrictionId: UUID

    @Column(name = "scope_type", nullable = false, length = 8)
    lateinit var scopeType: String

    @Column(name = "scope_id", nullable = false)
    lateinit var scopeId: UUID

    @Column(name = "scope_currency", length = 3)
    var scopeCurrency: String? = null

    @Column(name = "source", nullable = false, length = 16)
    lateinit var source: String

    @Column(name = "legal_kind", length = 20)
    var legalKind: String? = null

    @Column(name = "representation_ref")
    var representationRef: UUID? = null

    @Column(name = "revision", nullable = false)
    var revision: Long = 0

    @Column(name = "disposition", nullable = false, length = 8)
    lateinit var disposition: String

    @Column(name = "full_hold", nullable = false)
    var fullHold: Boolean = false

    @Column(name = "limited_amount", precision = 19, scale = 4)
    var limitedAmount: BigDecimal? = null

    @Column(name = "protected_amount", precision = 19, scale = 4)
    var protectedAmount: BigDecimal? = null

    @Column(name = "tipping_off", nullable = false, length = 10)
    lateinit var tippingOff: String

    @Column(name = "content_sha256", nullable = false, length = 64)
    lateinit var contentSha256: String

    @Column(name = "watermark", nullable = false)
    lateinit var watermark: Instant

    @Column(name = "projected_at", nullable = false)
    lateinit var projectedAt: Instant

    fun toDomain(): AccountRestriction {
        val scope = when (scopeType) {
            PARTY -> RestrictionScope.Party(scopeId)
            ACCOUNT -> RestrictionScope.Account(scopeId)
            POCKET -> RestrictionScope.Pocket(scopeId, CurrencyCode.of(checkNotNull(scopeCurrency)))
            else -> error("Unsupported stored restriction scope $scopeType")
        }
        return AccountRestriction(
            restriction = Restriction(
                identity = RestrictionIdentity(
                    restrictionId = restrictionId,
                    source = RestrictionSource.valueOf(source),
                    scope = scope,
                    legalKind = legalKind?.let(LegalKind::valueOf),
                ),
                revision = revision,
                disposition = RestrictionDisposition.valueOf(disposition),
                amount = when {
                    fullHold -> RestrictionAmount.Full
                    limitedAmount != null -> RestrictionAmount.Limited(
                        limitedAmount!!,
                        (scope as RestrictionScope.Pocket).currency,
                    )
                    else -> null
                },
                protectedAmount = protectedAmount?.let {
                    RestrictionAmount.Limited(it, (scope as RestrictionScope.Pocket).currency)
                },
                tippingOff = TippingOffClass.valueOf(tippingOff),
                contentSha256 = contentSha256,
                representationRef = representationRef,
            ),
            watermark = watermark,
            projectedAt = projectedAt,
        )
    }

    companion object {
        private const val PARTY = "PARTY"
        private const val ACCOUNT = "ACCOUNT"
        private const val POCKET = "POCKET"

        fun from(value: AccountRestriction): AccountRestrictionEntity {
            val restriction = value.restriction
            val scope = restriction.identity.scope
            val scopeType = when (scope) {
                is RestrictionScope.Party -> PARTY
                is RestrictionScope.Account -> ACCOUNT
                is RestrictionScope.Pocket -> POCKET
            }
            val scopeId = when (scope) {
                is RestrictionScope.Party -> scope.partyId
                is RestrictionScope.Account -> scope.accountId
                is RestrictionScope.Pocket -> scope.accountId
            }
            return AccountRestrictionEntity().apply {
                restrictionId = restriction.restrictionId
                this.scopeType = scopeType
                this.scopeId = scopeId
                scopeCurrency = (scope as? RestrictionScope.Pocket)?.currency?.code
                source = restriction.identity.source.name
                legalKind = restriction.identity.legalKind?.name
                representationRef = restriction.representationRef
                revision = restriction.revision
                disposition = restriction.disposition.name
                fullHold = restriction.amount == RestrictionAmount.Full
                limitedAmount = (restriction.amount as? RestrictionAmount.Limited)?.value
                protectedAmount = restriction.protectedAmount?.value
                tippingOff = restriction.tippingOff.name
                contentSha256 = restriction.contentSha256
                watermark = value.watermark
                projectedAt = value.projectedAt
            }
        }
    }
}

@Entity
@Table(name = "account_restriction_watermark")
class AccountRestrictionWatermarkEntity {
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    var id: Boolean = true

    @Column(name = "watermark", nullable = false)
    lateinit var watermark: Instant

    @Column(name = "observed_at", nullable = false)
    lateinit var observedAt: Instant

    fun toDomain() = AccountRestrictionWatermark(watermark, observedAt)
}
