// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class ExternalDisclosureBoundaryEvidenceTest {
    private val id = UUID.fromString("00000000-0000-0000-0000-000000000701")
    private val delegationId = UUID.fromString("00000000-0000-0000-0000-000000000732")
    private val documentId = UUID.fromString("00000000-0000-0000-0000-000000000733")
    private val createdAt = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneOffset.UTC)
    private val expiresAt = createdAt.plusDays(1)
    private val linkHash = "07eae33d3afb98106e1990c29a9a57f181121a1b727a0f543263e1197cf8434f"
    private val otpHash = "48493c9768953d4193155176556ae8d2ec43747ea327da932333aff30a773e41"

    private fun disclosure(
        verifiedAt: OffsetDateTime? = null,
        failedOtpAttempts: Int = 0,
        lockedAt: OffsetDateTime? = null,
        revokedAt: OffsetDateTime? = null,
    ) = ExternalDisclosure(
        id = id,
        delegationId = delegationId,
        documentId = documentId,
        recipientLabel = "External auditor",
        linkSecretHash = linkHash,
        otpHash = otpHash,
        expiresAt = expiresAt,
        maxViews = 2,
        createdAt = createdAt,
        verifiedAt = verifiedAt,
        failedOtpAttempts = failedOtpAttempts,
        lockedAt = lockedAt,
        revokedAt = revokedAt,
    )

    @Test
    fun `secret hashes match independently calculated domain-separated SHA-256 vectors`() {
        assertThat(ExternalDisclosure.secretHash(id, "opaque-link-secret")).isEqualTo(linkHash)
        assertThat(ExternalDisclosure.secretHash(id, "248913")).isEqualTo(otpHash)
        assertThat(ExternalDisclosure.secretHash(id, "248914")).isNotEqualTo(otpHash)
        assertThatThrownBy { ExternalDisclosure.secretHash(id, " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `persisted disclosure fields and OTP comparison retain exact evidence`() {
        val disclosure = disclosure(
            verifiedAt = createdAt.plusMinutes(1),
            revokedAt = createdAt.plusHours(1),
        ).copy(viewedAt = listOf(createdAt.plusMinutes(2)))

        assertThat(disclosure.id).isEqualTo(id)
        assertThat(disclosure.delegationId).isEqualTo(delegationId)
        assertThat(disclosure.documentId).isEqualTo(documentId)
        assertThat(disclosure.recipientLabel).isEqualTo("External auditor")
        assertThat(disclosure.linkSecretHash).isEqualTo(linkHash)
        assertThat(disclosure.otpHash).isEqualTo(otpHash)
        assertThat(disclosure.expiresAt).isEqualTo(expiresAt)
        assertThat(disclosure.maxViews).isEqualTo(2)
        assertThat(disclosure.createdAt).isEqualTo(createdAt)
        assertThat(disclosure.verifiedAt).isEqualTo(createdAt.plusMinutes(1))
        assertThat(disclosure.viewedAt).containsExactly(createdAt.plusMinutes(2))
        assertThat(disclosure.revokedAt).isEqualTo(createdAt.plusHours(1))
        assertThat(disclosure.matchesOtp("248913")).isTrue()
        assertThat(disclosure.matchesOtp("000000")).isFalse()
    }

    @Test
    fun `successful OTP verification is timestamped once and wrong attempts lock at five`() {
        val verifiedAt = createdAt.plusMinutes(3)
        val verified = disclosure().verifyOtpAttempt("248913", verifiedAt)

        assertThat(verified.verifiedAt).isEqualTo(verifiedAt)
        assertThat(verified.failedOtpAttempts).isZero()
        assertThat(verified.verifyOtpAttempt("248913", verifiedAt.plusMinutes(1))).isSameAs(verified)

        var attacked = disclosure()
        repeat(ExternalDisclosure.MAX_FAILED_OTP_ATTEMPTS) { index ->
            attacked = attacked.verifyOtpAttempt("000000", createdAt.plusMinutes(index.toLong() + 1))
            assertThat(attacked.failedOtpAttempts).isEqualTo(index + 1)
        }
        assertThat(attacked.lockedAt).isEqualTo(createdAt.plusMinutes(5))
        assertThatThrownBy { attacked.verifyOtpAttempt("248913", createdAt.plusMinutes(6)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `view consumption and revocation retain terminal timestamps`() {
        val verifiedAt = createdAt.plusMinutes(1)
        val viewedAt = createdAt.plusMinutes(2)
        val revokedAt = createdAt.plusMinutes(3)
        val disclosure = disclosure(verifiedAt = verifiedAt)

        val viewed = disclosure.consumeView("opaque-link-secret", viewedAt)
        val revoked = viewed.revoke(revokedAt)

        assertThat(viewed.viewedAt).containsExactly(viewedAt)
        assertThat(revoked.revokedAt).isEqualTo(revokedAt)
        assertThat(revoked.revoke(revokedAt.plusMinutes(1))).isSameAs(revoked)
        assertThatThrownBy { revoked.requireReleasable("opaque-link-secret", revokedAt.plusMinutes(1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { disclosure.requireReleasable("wrong-secret", viewedAt) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
