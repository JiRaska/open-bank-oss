// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.infrastructure.persistence.repository.RevisionIrCopyRepositoryImpl
import com.openbank.account.shadow.ShadowFixtures
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * ADR-0403 D5 (V46, #18533) against real Postgres: the ML-DSA-87 half survives the local copy, so a
 * dual-signed revision re-read after a restart is verified with the half it was fetched with.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class RevisionIrCopyMlDsaIT {

    @Inject
    lateinit var copies: RevisionIrCopyRepositoryImpl

    private fun <T> onVertxContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    @Test
    fun `a local copy keeps its ML-DSA half, and a classical-only copy keeps none`(): Unit = onVertxContext {
        // Unique product code: the database is shared with every other IT of this module.
        val product = "IT-${UUID.randomUUID()}"
        for (half in listOf(MlDsaIrSignature("ml-dsa", "aGFsZg=="), null)) {
            val revisionId = UUID.randomUUID()
            val identity = ShadowFixtures.identity(revisionId).copy(productCode = product)
            val copy = StoredRevisionIr(
                revisionId = revisionId.toString(),
                hasIr = true,
                revisionHash = identity.revisionHash,
                irJson = ShadowFixtures.CURRENT_ACCOUNT,
                signature = ShadowFixtures.signer.sign(identity),
                identity = identity,
                contentHash = ShadowFixtures.CONTENT_HASH,
                mlDsa = half,
            )
            copies.store(copy)
            assertThat(copies.find(revisionId.toString())).isEqualTo(copy)
        }
    }

    @Test
    fun `the first dual revision number is the lowest stored one with a half, per product`(): Unit = onVertxContext {
        val product = "IT-${UUID.randomUUID()}"
        suspend fun store(number: Long, half: MlDsaIrSignature?) {
            val revisionId = UUID.randomUUID()
            val identity = ShadowFixtures.identity(revisionId)
                .copy(productCode = product, revisionNumber = number)
            copies.store(
                StoredRevisionIr(
                    revisionId = revisionId.toString(),
                    hasIr = true,
                    revisionHash = identity.revisionHash,
                    irJson = ShadowFixtures.CURRENT_ACCOUNT,
                    signature = ShadowFixtures.signer.sign(identity),
                    identity = identity,
                    contentHash = ShadowFixtures.CONTENT_HASH,
                    mlDsa = half,
                ),
            )
        }
        store(1, null)
        assertThat(copies.firstDualRevisionNumber(product)).isNull()
        store(5, MlDsaIrSignature("ml-dsa", "aGFsZg=="))
        store(3, MlDsaIrSignature("ml-dsa", "aGFsZg=="))
        assertThat(copies.firstDualRevisionNumber(product)).isEqualTo(3L)
    }
}
