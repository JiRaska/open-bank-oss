// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.ApprovalPolicy
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.libs.domain.event.DomainEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationEventOptionalEvidenceTest {
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000761")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000762")
    private val granteeId = UUID.fromString("00000000-0000-0000-0000-000000000763")
    private val resourceId = UUID.fromString("00000000-0000-0000-0000-000000000764")
    private val groupId = UUID.fromString("00000000-0000-0000-0000-000000000765")
    private val occurredAt = Instant.parse("2026-11-29T12:00:00Z")
    private val validFrom = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC)
    private val capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES)

    private fun assertPartyEvent(event: DomainEvent, eventType: String, granteeClientId: String?) {
        assertThat(event.aggregateType).isEqualTo("DelegationGrant")
        assertThat(event.eventType).isEqualTo(eventType)
        assertThat(event.version).isEqualTo(1)
        assertThat(granteeClientId).isNull()
    }

    @Test
    fun `offered event preserves optional approval binding and absent client identity`() {
        val event = DelegationOffered(
            aggregateId = grantId,
            lifecycleRevision = 0,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            capabilities = capabilities,
            approvalPolicy = ApprovalPolicy.N_OF_M,
            requiredApprovals = 2,
            approvalGroupId = groupId,
            approvalGroupRevision = 7,
            validFrom = validFrom,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationOffered", event.granteeClientId)
        assertThat(event.approvalPolicy).isEqualTo(ApprovalPolicy.N_OF_M)
        assertThat(event.requiredApprovals).isEqualTo(2)
        assertThat(event.approvalGroupId).isEqualTo(groupId)
        assertThat(event.approvalGroupRevision).isEqualTo(7)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
    }

    @Test
    fun `reinstated event preserves optional approval binding and absent client identity`() {
        val event = DelegationReinstated(
            aggregateId = grantId,
            lifecycleRevision = 6,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            capabilities = capabilities,
            approvalPolicy = ApprovalPolicy.N_OF_M,
            requiredApprovals = 3,
            approvalGroupId = groupId,
            approvalGroupRevision = 8,
            validFrom = validFrom,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationReinstated", event.granteeClientId)
        assertThat(event.approvalPolicy).isEqualTo(ApprovalPolicy.N_OF_M)
        assertThat(event.requiredApprovals).isEqualTo(3)
        assertThat(event.approvalGroupId).isEqualTo(groupId)
        assertThat(event.approvalGroupRevision).isEqualTo(8)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
    }

    @Test
    fun `activated event retains explicit PARTY class and absent client identity`() {
        val event = DelegationActivated(
            aggregateId = grantId,
            lifecycleRevision = 1,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            capabilities = capabilities,
            validFrom = validFrom,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationActivated", event.granteeClientId)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
        assertThat(event.approvalGroupId).isNull()
        assertThat(event.approvalGroupRevision).isNull()
    }

    @Test
    fun `suspended event retains explicit PARTY class and absent client identity`() {
        val event = DelegationSuspended(
            aggregateId = grantId,
            lifecycleRevision = 2,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            capabilities = capabilities,
            reason = "risk hold",
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationSuspended", event.granteeClientId)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
        assertThat(event.reason).isEqualTo("risk hold")
    }

    @Test
    fun `declined event retains explicit PARTY class and absent client identity`() {
        val event = DelegationDeclined(
            aggregateId = grantId,
            lifecycleRevision = 1,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationDeclined", event.granteeClientId)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
    }

    @Test
    fun `expired event retains explicit PARTY class and absent client identity`() {
        val event = DelegationExpired(
            aggregateId = grantId,
            lifecycleRevision = 3,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationExpired", event.granteeClientId)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
    }

    @Test
    fun `renounced event retains explicit PARTY class and absent client identity`() {
        val event = DelegationRenounced(
            aggregateId = grantId,
            lifecycleRevision = 4,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = resourceId,
            occurredAt = occurredAt,
        )

        assertPartyEvent(event, "DelegationRenounced", event.granteeClientId)
        assertThat(event.granteeType).isEqualTo(DelegationGranteeType.PARTY)
    }
}
