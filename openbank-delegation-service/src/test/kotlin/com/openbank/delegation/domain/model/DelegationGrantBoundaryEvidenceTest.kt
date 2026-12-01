// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationGrantBoundaryEvidenceTest {
    private val now = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneOffset.UTC)
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000701")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000702")
    private val granteeId = UUID.fromString("00000000-0000-0000-0000-000000000703")
    private val accountId = UUID.fromString("00000000-0000-0000-0000-000000000704")
    private val groupId = UUID.fromString("00000000-0000-0000-0000-000000000705")
    private val actorId = UUID.fromString("00000000-0000-0000-0000-000000000706")

    private fun money(value: String, currency: String = "CZK") = Money(BigDecimal(value), CurrencyCode(currency))

    private fun grant(
        status: DelegationStatus = DelegationStatus.OFFERED,
        perTransactionLimit: Money? = null,
        approvalPolicy: ApprovalPolicy = ApprovalPolicy.SOLO,
        requiredApprovals: Int? = null,
        approvalGroupId: UUID? = null,
        approvalGroupRevision: Long? = null,
    ) = DelegationGrant(
        id = grantId,
        grantorPartyId = grantorId,
        granteePartyId = granteeId,
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = accountId,
        capabilities = setOf(DelegationCapability.ACCOUNT_INITIATE_PAYMENT),
        approvalPolicy = approvalPolicy,
        requiredApprovals = requiredApprovals,
        approvalGroupId = approvalGroupId,
        approvalGroupRevision = approvalGroupRevision,
        perTransactionLimit = perTransactionLimit,
        validFrom = now.minusDays(1),
        validTo = now.plusDays(1),
        status = status,
        lifecycleRevision = 4,
        note = "delegated operating account",
        createdAt = now.minusDays(2),
        updatedAt = now.minusDays(1),
    )

    @Test
    fun `N_OF_M requires two approvals and a positive immutable group revision`() {
        val valid = grant(
            approvalPolicy = ApprovalPolicy.N_OF_M,
            requiredApprovals = 2,
            approvalGroupId = groupId,
            approvalGroupRevision = 1,
        )

        assertThat(valid.requiredApprovals).isEqualTo(2)
        assertThat(valid.approvalGroupId).isEqualTo(groupId)
        assertThat(valid.approvalGroupRevision).isEqualTo(1)
        assertThatThrownBy {
            grant(
                approvalPolicy = ApprovalPolicy.N_OF_M,
                requiredApprovals = 2,
                approvalGroupId = groupId,
                approvalGroupRevision = 0,
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            grant(
                approvalPolicy = ApprovalPolicy.N_OF_M,
                requiredApprovals = 1,
                approvalGroupId = groupId,
                approvalGroupRevision = 1,
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `MCP client id accepts exactly the persisted ceiling and rejects one more character`() {
        val clientId = "c".repeat(DelegationGrant.CLIENT_ID_MAX_LENGTH)
        val mcpGrant = DelegationGrant(
            grantorPartyId = grantorId,
            granteePartyId = DelegationGrant.mcpClientGranteeId(clientId),
            granteeType = DelegationGranteeType.MCP_CLIENT,
            granteeClientId = clientId,
            granteeKeyThumbprint = "A".repeat(43),
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = accountId,
            capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
            validFrom = now,
            validTo = null,
            createdAt = now,
            updatedAt = now,
        )

        assertThat(mcpGrant.granteeClientId).hasSize(255)
        assertThatThrownBy {
            mcpGrant.copy(
                granteeClientId = clientId + "c",
                granteePartyId = DelegationGrant.mcpClientGranteeId(clientId + "c"),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("at most 255")
    }

    @Test
    fun `per-transaction ceiling is inclusive and never ignores amount or currency`() {
        val limited = grant(perTransactionLimit = money("100.00"))
        val unlimited = grant()

        assertThat(limited.withinLimits(money("100.00"))).isTrue()
        assertThat(limited.withinLimits(money("100.01"))).isFalse()
        assertThat(limited.withinLimits(money("100.00", "EUR"))).isFalse()
        assertThat(limited.covers(DelegationCapability.ACCOUNT_INITIATE_PAYMENT, null)).isFalse()
        assertThat(limited.covers(DelegationCapability.ACCOUNT_INITIATE_PAYMENT, money("100.00"))).isTrue()
        assertThat(unlimited.withinLimits(money("999999.99"))).isTrue()
        assertThat(unlimited.covers(DelegationCapability.ACCOUNT_INITIATE_PAYMENT, null)).isTrue()
        assertThat(limited.covers(DelegationCapability.ACCOUNT_READ_BALANCES, money("1.00"))).isFalse()
    }

    @Test
    fun `revocation accepts offered and suspended states with exact closure evidence`() {
        listOf(DelegationStatus.OFFERED, DelegationStatus.SUSPENDED).forEach { initial ->
            val revoked = grant(status = initial).revoke(actorId, "risk decision", now)

            assertThat(revoked.status).isEqualTo(DelegationStatus.REVOKED)
            assertThat(revoked.lifecycleRevision).isEqualTo(5)
            assertThat(revoked.updatedAt).isEqualTo(now)
            assertThat(revoked.closedAt).isEqualTo(now)
            assertThat(revoked.closedBy).isEqualTo(actorId)
            assertThat(revoked.closedReason).isEqualTo("risk decision")
        }
        assertThatThrownBy { grant(status = DelegationStatus.DECLINED).revoke(actorId, "too late", now) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `only an active grant expires and optional note remains intact`() {
        val expired = grant(status = DelegationStatus.ACTIVE).expire(now)

        assertThat(expired.status).isEqualTo(DelegationStatus.EXPIRED)
        assertThat(expired.lifecycleRevision).isEqualTo(5)
        assertThat(expired.closedAt).isEqualTo(now)
        assertThat(expired.note).isEqualTo("delegated operating account")
        assertThatThrownBy { grant().expire(now) }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `object disclosure vocabulary and denial evidence retain exact values`() {
        val exposure = Exposure(
            redactionRules = listOf("mask-account"),
            maxViews = 1,
            watermark = false,
            allowDownload = true,
        )
        val denied = DelegationCheckResult.Denied("ceiling exceeded", "LIMIT_EXCEEDED")

        assertThat(exposure.redactionRules).containsExactly("mask-account")
        assertThat(exposure.maxViews).isEqualTo(1)
        assertThat(exposure.watermark).isFalse()
        assertThat(exposure.allowDownload).isTrue()
        assertThat(Exposure().watermark).isTrue()
        assertThat(Exposure().allowDownload).isFalse()
        assertThatThrownBy { exposure.copy(maxViews = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(DelegationGrant.OBJECT_RESOURCE_TYPES).containsExactlyInAnyOrder(
            DelegationResourceType.PAYMENT,
            DelegationResourceType.STATEMENT,
            DelegationResourceType.DOCUMENT,
        )
        assertThat(denied.reason).isEqualTo("ceiling exceeded")
        assertThat(denied.code).isEqualTo("LIMIT_EXCEEDED")
    }
}
