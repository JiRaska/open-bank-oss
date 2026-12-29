// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.contract

import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaMethod
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import java.time.OffsetDateTime
import java.util.UUID

/** The spent challenge delegation-service reads before it holds a payment for co-signature. */
object HeldPaymentApprovalPactFixture {
    const val STATE = "a consumed payment APPROVAL SCA challenge exists"
    val challengeId: UUID = UUID.fromString("c1575900-0000-4000-8000-000000000001")
    private val digest = "c".repeat(64)

    fun challenge(version: Int): ScaChallenge {
        val now = OffsetDateTime.now()
        return ScaChallenge(
            id = challengeId,
            partyId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            purpose = ScaPurpose.APPROVAL,
            method = ScaMethod.PUSH_NOTIFICATION,
            status = ScaStatus.COMPLETED,
            expiresAt = now.plusMinutes(5),
            completedAt = now,
            consumedAt = now,
            createdAt = now,
            version = version,
            dynamicLinkingData = DynamicLinkingData(
                amount = "120000.00",
                currency = "CZK",
                creditorIban = "CZ6508000000192000145399",
                creditorName = null,
                reference = null,
                approvalRequestId = "payee-verification:$digest",
                payloadSha256 = digest,
            ),
        )
    }
}
