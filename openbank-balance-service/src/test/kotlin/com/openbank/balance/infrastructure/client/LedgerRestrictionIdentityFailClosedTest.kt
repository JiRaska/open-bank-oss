// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import com.openbank.balance.application.port.out.PermitRequest
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.confirmVerified
import io.mockk.mockk
import io.quarkus.runtime.Startup
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * #16324: the deployed secret ref is optional, so a missing credential must degrade ONLY the
 * restriction permit path, fail closed, and be visible (eager bean + gauge). Remove the
 * requireConfigured() guard from any adapter method and its case here goes red.
 */
class LedgerRestrictionIdentityFailClosedTest {
    private val id = UUID.randomUUID()

    private fun identity(secret: String?, registry: SimpleMeterRegistry = SimpleMeterRegistry()) =
        LedgerRestrictionIdentity(Optional.ofNullable(secret), registry)

    @Test
    fun `an absent or blank credential reports unconfigured and the gauge reads 0`() {
        listOf(null, "", "  ").forEach { secret ->
            val registry = SimpleMeterRegistry()
            assertThat(identity(secret, registry).configured).isFalse()
            assertThat(registry.get(GAUGE).gauge().value()).isEqualTo(0.0)
        }
        val registry = SimpleMeterRegistry()
        assertThat(identity("s3cr3t-for-test", registry).configured).isTrue()
        assertThat(registry.get(GAUGE).gauge().value()).isEqualTo(1.0)
    }

    @Test
    fun `the identity bean is eager, so its warning fires at boot`() {
        assertThat(LedgerRestrictionIdentity::class.java.isAnnotationPresent(Startup::class.java)).isTrue()
    }

    @Test
    fun `without a credential every restriction call is refused before reaching the ledger`() {
        val client = mockk<LedgerRestrictionPermitClient>()
        val adapter = LedgerRestrictionPermitAdapter(client, identity(null))

        assertThatThrownBy {
            runBlocking { adapter.accountRevision(id) }
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            runBlocking { adapter.revoke(id, "CZK", id) }
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            runBlocking {
                adapter.issue(
                    PermitRequest(
                        accountId = id,
                        currency = "CZK",
                        amount = BigDecimal.ONE,
                        transactionId = id,
                        accountRevision = 1,
                        verificationRef = id,
                        actorPartyId = id,
                        reservationRef = id,
                        expiresAt = Instant.parse("2026-12-09T12:00:00Z"),
                        posting = emptyMap(),
                    ),
                )
            }
        }.isInstanceOf(IllegalStateException::class.java)
        confirmVerified(client)
    }

    private companion object {
        const val GAUGE = "openbank.balance.ledger.restriction.identity.configured"
    }
}
