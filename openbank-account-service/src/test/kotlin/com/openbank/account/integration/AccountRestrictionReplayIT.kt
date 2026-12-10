// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.integration.AccountRestrictionReplayResource.Companion.PRELOADED_ID
import com.openbank.libs.restriction.RestrictionScope
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@QuarkusTest
@QuarkusTestResource(AccountRestrictionReplayResource::class)
class AccountRestrictionReplayIT {
    @Inject
    lateinit var projection: AccountRestrictionProjection

    @Test
    fun `a new consumer group replays an existing compacted snapshot before serving standing`() {
        val restored = awaitProjection()

        assertThat(restored).isNotNull
        assertThat(restored!!.restriction.restrictionId).isEqualTo(PRELOADED_ID)
        assertThat(restored.restriction.identity.scope)
            .isEqualTo(RestrictionScope.Account(AccountRestrictionReplayResource.PRELOADED_SCOPE))
    }

    private fun awaitProjection() = run {
        repeat(60) {
            val found = VertxContextSupport.subscribeAndAwait {
                uni(CoroutineScope(Dispatchers.Unconfined)) { projection.findById(PRELOADED_ID) }
            }
            if (found != null) return@run found
            Thread.sleep(250)
        }
        null
    }
}
