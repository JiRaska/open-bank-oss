// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.contract

import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaMethod
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.OffsetDateTime
import java.util.UUID

/**
 * States and caller for psd2-service's `ConsentApprovalPactConsumerTest` and `PaymentPactConsumerTest`
 * (#15016). Only psd2's own principal may raise or spend these challenges, so the replay has to be that principal.
 */
object Psd2ConsentApprovalPactFixture {
    const val INITIATE_STATE = "psd2-service may ask the PSU to approve a consent"
    const val COMPLETED_STATE = "a consent approval the PSU has given to psd2-service exists"
    const val PENDING_STATE = "a consent approval the PSU has not decided yet exists"
    const val REFUSED_STATE = "a consent approval the PSU has refused exists"
    const val UNKNOWN_STATE = "no third-party consent approval exists for the requested challenge id"
    const val PAYMENT_INITIATE_STATE = "psd2-service may ask the PSU to approve a payment"
    const val PAYMENT_COMPLETED_STATE = "a payment approval the PSU has given to psd2-service exists"
    val STATES = setOf(
        INITIATE_STATE,
        COMPLETED_STATE,
        PENDING_STATE,
        REFUSED_STATE,
        UNKNOWN_STATE,
        PAYMENT_INITIATE_STATE,
        PAYMENT_COMPLETED_STATE,
    )

    /** Must equal the ids in openbank-psd2-service's two consumer tests, which also use 000000000004 as unknown. */
    val completedId: UUID = UUID.fromString("b5016001-0000-4000-8000-000000000001")
    val pendingId: UUID = UUID.fromString("b5016001-0000-4000-8000-000000000002")
    val refusedId: UUID = UUID.fromString("b5016001-0000-4000-8000-000000000003")
    val paymentId: UUID = UUID.fromString("b5016001-0000-4000-8000-000000000005")
    private val partyId = UUID.fromString("b5016002-0000-4000-8000-000000000001")
    private const val APPROVAL = "psd2-consent:a5016001-0000-4000-8000-000000000001"

    val identity: QuarkusSecurityIdentity
        get() {
            val jwt = mockk<JsonWebToken>(relaxed = true)
            every { jwt.name } returns "service-account-openbank-psd2"
            every { jwt.subject } returns "synthetic-psd2-subject"
            every { jwt.getClaim<String>("azp") } returns "openbank-psd2"
            every { jwt.getClaim<String>("preferred_username") } returns "service-account-openbank-psd2"
            return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
        }

    fun completed(version: Int) = challenge(completedId, ScaStatus.COMPLETED, version)

    fun pending(version: Int) = challenge(pendingId, ScaStatus.PENDING, version)

    fun refused(version: Int) = challenge(refusedId, ScaStatus.FAILED, version)

    fun completedPayment(version: Int) = completed(version).copy(
        id = paymentId,
        purpose = ScaPurpose.APPROVAL,
        dynamicLinkingData = DynamicLinkingData(
            amount = "250.00",
            currency = "CZK",
            creditorIban = "CZ4501000000000123456788",
            creditorName = "Synthetic Payee",
            reference = null,
            approvalRequestId = "psd2-payment:c5016001-0000-4000-8000-000000000001",
            payloadSha256 = "ab".repeat(32),
        ),
    )

    private fun challenge(id: UUID, status: ScaStatus, version: Int): ScaChallenge {
        val now = OffsetDateTime.now()
        return ScaChallenge(
            id = id,
            version = version,
            partyId = partyId,
            purpose = ScaPurpose.CONSENT_GRANT,
            method = ScaMethod.PUSH_NOTIFICATION,
            status = status,
            expiresAt = now.plusMinutes(5),
            completedAt = now.takeIf { status == ScaStatus.COMPLETED },
            createdAt = now,
            dynamicLinkingData = DynamicLinkingData(
                amount = null,
                currency = null,
                creditorIban = null,
                creditorName = null,
                reference = APPROVAL,
                approvalRequestId = APPROVAL,
            ),
        )
    }
}
