// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.integration.AccountRestrictionReplayResource.Companion.PRELOADED_ID
import com.openbank.libs.restriction.RestrictionScope
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@QuarkusTest
@TestProfile(AccountRestrictionReplayIT.IsolatedBrokerProfile::class)
class AccountRestrictionReplayIT {
    /**
     * Own Quarkus boot with ONLY this class's broker resource: the module's shared Postgres+Redpanda
     * resource is global, and a second `kafka.bootstrap.servers` in the same boot decides which broker
     * the connector binds to (and which one the seed reached). `@TestProfile` is per class, like
     * `AccountOutboxAtomicityIT`, so nothing here leaks into the other ITs.
     */
    class IsolatedBrokerProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(

            QuarkusTestProfile.TestResourceEntry(AccountRestrictionReplayResource::class.java),

        )
    }

    @Inject
    lateinit var projection: AccountRestrictionProjection

    @Inject
    lateinit var coverage: AccountRestrictionCoverage

    @Inject
    lateinit var standingService: AccountRestrictionStandingService

    @BeforeEach
    fun cleanFailures() {
        DriverManager.getConnection(
            ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
            "openbank",
            "openbank_secret",
        ).use { database ->
            database.createStatement().use { it.executeUpdate("DELETE FROM account_restriction_source_failure") }
        }
    }

    @Test
    fun `a new consumer group replays an existing compacted snapshot before serving standing`() {
        val restored = awaitProjection()

        assertThat(restored).isNotNull
        assertThat(restored!!.restriction.restrictionId).isEqualTo(PRELOADED_ID)
        assertThat(restored.restriction.identity.scope)
            .isEqualTo(RestrictionScope.Account(AccountRestrictionReplayResource.PRELOADED_SCOPE))
        assertThat(awaitCoverage()).isNotNull()

        val emptyScope = VertxContextSupport.subscribeAndAwait {
            uni(CoroutineScope(Dispatchers.Unconfined)) {
                standingService.standing(UUID.randomUUID(), UUID.randomUUID(), Duration.ofMinutes(5))
            }
        }
        assertThat(emptyScope.standing?.mayDebit).isTrue()
        assertThat(emptyScope.standing?.mayCredit).isTrue()
        assertThat(emptyScope.fresh).isTrue()
    }

    private fun awaitCoverage() = run {
        repeat(240) {
            val verifiedAt = VertxContextSupport.subscribeAndAwait {
                uni(CoroutineScope(Dispatchers.Unconfined)) { coverage.verifiedAt() }
            }
            if (verifiedAt != null) return@run verifiedAt
            Thread.sleep(250)
        }
        null
    }

    private fun awaitProjection() = run {
        repeat(240) {
            val found = VertxContextSupport.subscribeAndAwait {
                uni(CoroutineScope(Dispatchers.Unconfined)) { projection.findById(PRELOADED_ID) }
            }
            if (found != null) return@run found
            Thread.sleep(250)
        }
        null
    }
}
