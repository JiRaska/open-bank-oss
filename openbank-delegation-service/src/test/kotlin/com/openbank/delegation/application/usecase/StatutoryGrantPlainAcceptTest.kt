// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.GrantorAuthority
import com.openbank.delegation.application.port.out.GrantorAuthorityClient
import com.openbank.delegation.application.port.out.GrantorAuthorityVerdict
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.application.port.out.ScaChallengeSnapshot
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A jointly issued grant is verified only against its committed statutory issue operation, and
 * only the statutory acceptance flow may run that check. The plain accept route must refuse such a
 * grant before spending SCA, even when the joint issuer evidence is still current — otherwise a
 * single grantee signature would activate a grant the statutory flow requires a quorum to accept.
 */
class StatutoryGrantPlainAcceptTest {

    private val repository: DelegationRepository = mockk()
    private val scaClient: ScaChallengeClient = mockk()
    private val authorityClient: GrantorAuthorityClient = mockk()
    private val statutoryIssuer: StatutoryDelegationIssuerVerifier = mockk()
    private val clock: Clock = Clock.fixed(Instant.parse("2026-07-31T12:00:00Z"), ZoneOffset.UTC)
    private val now: OffsetDateTime = OffsetDateTime.now(clock)
    private val grantor: UUID = UUID.randomUUID()
    private val grantee: UUID = UUID.randomUUID()

    private val service = DelegationService(
        repository,
        scaClient,
        mockk(),
        authorityClient,
        mockk(),
        mockk(),
        false,
        clock,
        statutoryIssuer,
    )

    @Test
    fun `plain accept refuses a jointly issued grant before SCA or save`() {
        val grant = DelegationGrant(
            grantorPartyId = grantor,
            granteePartyId = grantee,
            resourceType = DelegationResourceType.ACCOUNT,
            resourceId = UUID.randomUUID(),
            capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
            validFrom = now,
            validTo = now.plusDays(30),
            grantorStatutoryOperationId = UUID.randomUUID(),
            createdAt = now,
            updatedAt = now,
        )
        coEvery { repository.findById(grant.id) } returns grant
        coEvery { statutoryIssuer.requireCurrent(any()) } returns Unit
        coEvery { authorityClient.authorityFor(any(), any()) } returns
            GrantorAuthority(GrantorAuthorityVerdict.AUTHORIZED)
        coEvery { scaClient.getChallenge(any()) } answers {
            ScaChallengeSnapshot(firstArg(), grantee, "DELEGATION_ACCEPT", "COMPLETED")
        }
        coEvery { scaClient.consumeChallenge(any(), any(), any()) } answers {
            ScaChallengeSnapshot(firstArg(), secondArg(), "DELEGATION_ACCEPT", "COMPLETED")
        }
        coEvery { repository.save(any<DelegationGrant>(), any()) } answers { firstArg() }

        assertThatThrownBy {
            runBlocking { service.accept(grant.id, grantee, UUID.randomUUID(), grantee) }
        }.isInstanceOf(DelegationGrantorAuthorityException::class.java)
            .hasMessageContaining("statutory acceptance")

        coVerify(exactly = 0) { statutoryIssuer.requireCurrent(any()) }
        coVerify(exactly = 0) { scaClient.consumeChallenge(any(), any(), any()) }
        coVerify(exactly = 0) { repository.save(any<DelegationGrant>(), any()) }
    }
}
