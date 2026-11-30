// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.ApprovalPolicy
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationResourceType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationLifecycleCompletionEvidenceTest {
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000531")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000532")
    private val granteeId = UUID.fromString("00000000-0000-0000-0000-000000000533")
    private val accountId = UUID.fromString("00000000-0000-0000-0000-000000000534")
    private val groupId = UUID.fromString("00000000-0000-0000-0000-000000000535")
    private val occurredAt = Instant.parse("2026-11-29T09:30:00Z")
    private val validFrom = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC)
    private val capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES)

    @Test
    fun `activated event retains the complete authority and approval snapshot`() {
        val event = DelegationActivated(
            aggregateId = grantId,
            lifecycleRevision = 9,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = accountId,
            capabilities = capabilities,
            approvalPolicy = ApprovalPolicy.N_OF_M,
            requiredApprovals = 2,
            approvalGroupId = groupId,
            approvalGroupRevision = 4,
            validFrom = validFrom,
            validTo = validFrom.plusDays(30),
            perTransactionLimit = EventMoney(BigDecimal("500.00"), "CZK"),
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(grantId)
        assertThat(event.lifecycleRevision).isEqualTo(9)
        assertThat(event.grantorPartyId).isEqualTo(grantorId)
        assertThat(event.granteePartyId).isEqualTo(granteeId)
        assertThat(event.resourceType).isEqualTo(DelegationResourceType.ACCOUNT)
        assertThat(event.resourceId).isEqualTo(accountId)
        assertThat(event.capabilities).containsExactly(DelegationCapability.ACCOUNT_READ_BALANCES)
        assertThat(event.approvalGroupId).isEqualTo(groupId)
        assertThat(event.approvalGroupRevision).isEqualTo(4)
        assertThat(event.validTo).isEqualTo(validFrom.plusDays(30))
        assertThat(event.perTransactionLimit).isEqualTo(EventMoney(BigDecimal("500.00"), "CZK"))
        assertThat(event.aggregateType).isEqualTo("DelegationGrant")
        assertThat(event.eventType).isEqualTo("DelegationActivated")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `declined event retains parties and revision without inventing resource evidence`() {
        val event = DelegationDeclined(
            aggregateId = grantId,
            lifecycleRevision = 10,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(grantId)
        assertThat(event.lifecycleRevision).isEqualTo(10)
        assertThat(event.grantorPartyId).isEqualTo(grantorId)
        assertThat(event.granteePartyId).isEqualTo(granteeId)
        assertThat(event.aggregateType).isEqualTo("DelegationGrant")
        assertThat(event.eventType).isEqualTo("DelegationDeclined")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `renounced and expired events retain the affected account authority`() {
        val renounced = DelegationRenounced(
            aggregateId = grantId,
            lifecycleRevision = 11,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = accountId,
            occurredAt = occurredAt,
        )
        val expired = DelegationExpired(
            aggregateId = grantId,
            lifecycleRevision = 12,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = accountId,
            occurredAt = occurredAt.plusSeconds(60),
        )

        assertThat(renounced.eventType).isEqualTo("DelegationRenounced")
        assertThat(renounced.lifecycleRevision).isEqualTo(11)
        assertThat(renounced.resourceType).isEqualTo(DelegationResourceType.ACCOUNT)
        assertThat(renounced.resourceId).isEqualTo(accountId)
        assertThat(renounced.aggregateType).isEqualTo("DelegationGrant")
        assertThat(renounced.version).isEqualTo(1)
        assertThat(renounced.occurredAt).isEqualTo(occurredAt)
        assertThat(expired.eventType).isEqualTo("DelegationExpired")
        assertThat(expired.lifecycleRevision).isEqualTo(12)
        assertThat(expired.grantorPartyId).isEqualTo(grantorId)
        assertThat(expired.granteePartyId).isEqualTo(granteeId)
        assertThat(expired.resourceType).isEqualTo(DelegationResourceType.ACCOUNT)
        assertThat(expired.resourceId).isEqualTo(accountId)
        assertThat(expired.aggregateType).isEqualTo("DelegationGrant")
        assertThat(expired.version).isEqualTo(1)
        assertThat(expired.occurredAt).isEqualTo(occurredAt.plusSeconds(60))
    }
}
