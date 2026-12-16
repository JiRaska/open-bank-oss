// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.domestic.infrastructure.approval.PostgresApprovalStore
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

@QuarkusTest
@TestProfile(DurableApprovalStoreIT.Profile::class)
@QuarkusTestResource(DomesticPaymentBootSmokeIT.InMemoryKafkaResource::class, restrictToAnnotatedClass = true)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
    restrictToAnnotatedClass = true,
)
class DurableApprovalStoreIT {
    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf("openbank.approval.store" to "postgres")
    }

    @Inject
    lateinit var store: ApprovalStore

    @Test
    fun `approval preserves request binding and admits one concurrent claimant`() {
        assertInstanceOf(PostgresApprovalStore::class.java, store)
        val binding = ApprovalRequestBinding("a".repeat(64), "Domestic payment")
        val pending = runOnSafeVertxContext { store.create("payment.approve", "payment-1", "maker", binding = binding) }
        assertEquals(binding.fingerprint, runOnSafeVertxContext { store.find(pending.id)?.requestFingerprint })
        assertThrows(SelfApprovalNotAllowedException::class.java) {
            runOnSafeVertxContext { store.decide(pending.id, "maker", approve = true) }
        }
        runOnSafeVertxContext { store.decide(pending.id, "checker", approve = true) }

        val start = CyclicBarrier(2)
        val contenders = List(2) {
            CompletableFuture.supplyAsync {
                start.await(5, TimeUnit.SECONDS)
                try {
                    checkNotNull(runOnSafeVertxContext { store.markExecuted(pending.id) }).status
                } catch (_: InvalidApprovalStateException) {
                    null
                }
            }
        }
        assertEquals(listOf(ApprovalStatus.EXECUTED), contenders.mapNotNull { it.join() })
        assertEquals("checker", runOnSafeVertxContext { store.find(pending.id)?.decidedBy })
    }
}
