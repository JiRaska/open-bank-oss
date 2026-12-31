// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest.dto

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.openbank.delegation.domain.model.ApprovalPolicy
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationCheckResult
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationRecertificationAudience
import com.openbank.delegation.domain.model.DelegationRecertificationCycle
import com.openbank.delegation.domain.model.DelegationRecertificationStatus
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.Exposure
import com.openbank.libs.domain.money.Money
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

data class MoneyDto(val amount: BigDecimal, val currency: String) {
    fun toDomain(): Money = Money.of(amount, currency)

    companion object {
        fun from(m: Money): MoneyDto = MoneyDto(m.amount, m.currency.code)
    }
}

data class ExposureDto(
    val redactionRules: List<String> = emptyList(),
    val maxViews: Int? = null,
    val watermark: Boolean = true,
    val allowDownload: Boolean = false,
) {
    fun toDomain(): Exposure = Exposure(redactionRules, maxViews, watermark, allowDownload)

    companion object {
        fun from(e: Exposure): ExposureDto = ExposureDto(e.redactionRules, e.maxViews, e.watermark, e.allowDownload)
    }
}

data class OfferDelegationRequest(
    val grantorPartyId: UUID,
    val granteePartyId: UUID,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val capabilities: Set<DelegationCapability>,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.SOLO,
    val requiredApprovals: Int? = null,
    val approvalGroupId: UUID? = null,
    val perTransactionLimit: MoneyDto? = null,
    val dailyLimit: MoneyDto? = null,
    val monthlyLimit: MoneyDto? = null,
    val exposure: ExposureDto? = null,
    val recertificationAudience: DelegationRecertificationAudience? = null,
    val validTo: OffsetDateTime? = null,
    val grantScaSessionId: UUID,
    val note: String? = null,
)

data class PreviewDelegationRequest(
    val grantorPartyId: UUID,
    val granteePartyId: UUID,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val capabilities: Set<DelegationCapability>,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.SOLO,
    val requiredApprovals: Int? = null,
    val approvalGroupId: UUID? = null,
    val perTransactionLimit: MoneyDto? = null,
    val dailyLimit: MoneyDto? = null,
    val monthlyLimit: MoneyDto? = null,
    val exposure: ExposureDto? = null,
    val recertificationAudience: DelegationRecertificationAudience? = null,
    val validTo: OffsetDateTime? = null,
)

data class DelegationPreviewResponse(
    val valid: Boolean = true,
    val scaReference: String,
    val approvalGroupId: UUID?,
    val approvalGroupRevision: Long?,
    val requiredApprovals: Int?,
)

data class RevokeDelegationRequest(val reason: String)

data class SuspendDelegationRequest(val reason: String)

data class CheckDelegationRequest(
    val granteePartyId: UUID,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capability: DelegationCapability,
    val amount: MoneyDto? = null,
)

data class DelegationResponse(
    val id: UUID,
    val grantorPartyId: UUID,
    val granteePartyId: UUID,
    /**
     * Counterparty labels as snapshotted on the grant (issue #3604). Null on grants offered
     * before the field existed; a client must fall back to the party id rather than render a
     * blank, which on a consent screen reads as a name that failed to load.
     *
     * Disclosure boundary: every read path is party-scoped — `getDelegation` 404s a caller who is
     * neither grantor nor grantee, and the list endpoints refuse a party id other than the
     * authenticated one — so these names reach only the two parties to the grant and role-gated
     * bank staff. They are NOT a party-name lookup: nothing here resolves an arbitrary id.
     */
    val grantorName: String?,
    val granteeName: String?,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val approvalPolicy: ApprovalPolicy,
    val requiredApprovals: Int?,
    val approvalGroupId: UUID?,
    val approvalGroupRevision: Long?,
    val perTransactionLimit: MoneyDto?,
    val dailyLimit: MoneyDto?,
    val monthlyLimit: MoneyDto?,
    val exposure: ExposureDto?,
    val recertificationAudience: DelegationRecertificationAudience?,
    val validFrom: OffsetDateTime,
    val validTo: OffsetDateTime?,
    val status: DelegationStatus,
    val note: String?,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
    val closedAt: OffsetDateTime?,
    val closedReason: String?,
    val granteeType: DelegationGranteeType,
    val granteeClientId: String?,
) {
    companion object {
        fun from(g: DelegationGrant): DelegationResponse = DelegationResponse(
            id = g.id,
            grantorPartyId = g.grantorPartyId,
            granteePartyId = g.granteePartyId,
            grantorName = g.grantorName,
            granteeName = g.granteeName,
            resourceType = g.resourceType,
            resourceId = g.resourceId,
            capabilities = g.capabilities,
            approvalPolicy = g.approvalPolicy,
            requiredApprovals = g.requiredApprovals,
            approvalGroupId = g.approvalGroupId,
            approvalGroupRevision = g.approvalGroupRevision,
            perTransactionLimit = g.perTransactionLimit?.let { MoneyDto.from(it) },
            dailyLimit = g.dailyLimit?.let { MoneyDto.from(it) },
            monthlyLimit = g.monthlyLimit?.let { MoneyDto.from(it) },
            exposure = g.exposure?.let { ExposureDto.from(it) },
            recertificationAudience = g.recertificationAudience,
            validFrom = g.validFrom,
            validTo = g.validTo,
            status = g.status,
            note = g.note,
            createdAt = g.createdAt,
            updatedAt = g.updatedAt,
            closedAt = g.closedAt,
            closedReason = g.closedReason,
            granteeType = g.granteeType,
            granteeClientId = g.granteeClientId,
        )
    }
}

data class DelegationCheckResponse(val granted: Boolean, val reason: String? = null, val code: String? = null) {
    companion object {
        fun from(result: DelegationCheckResult): DelegationCheckResponse = when (result) {
            is DelegationCheckResult.Allowed -> DelegationCheckResponse(granted = true)

            is DelegationCheckResult.Denied -> DelegationCheckResponse(
                granted = false,
                reason = result.reason,
                code = result.code,
            )
        }
    }
}

/** Credentials supplied only through the public edge after a recipient opens a magic link. */
data class ExternalDisclosureOtpRequest(val linkSecret: String, val otp: String, val idempotencyKey: String)

/** Link credential for a verified external disclosure; never place this value in a URL or log. */
data class ExternalDisclosureLinkRequest(val linkSecret: String, val idempotencyKey: String)

data class DelegationRecertificationResponse(
    val id: UUID,
    val delegationId: UUID,
    val expectedLifecycleRevision: Long,
    val audience: DelegationRecertificationAudience,
    val sequence: Int,
    val dueAt: OffsetDateTime,
    val status: DelegationRecertificationStatus,
    val confirmedAt: OffsetDateTime?,
) {
    companion object {
        fun from(cycle: DelegationRecertificationCycle) = DelegationRecertificationResponse(
            id = cycle.id,
            delegationId = cycle.delegationId,
            expectedLifecycleRevision = cycle.expectedLifecycleRevision,
            audience = cycle.audience,
            sequence = cycle.sequence,
            dueAt = cycle.dueAt,
            status = cycle.status,
            confirmedAt = cycle.confirmedAt,
        )
    }
}
