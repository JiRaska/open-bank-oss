// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.ProductShadowQueuePort
import com.openbank.account.application.port.out.QueuedShadowInput
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.application.port.out.ShadowLegacySourcePort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.application.usecase.OpeningShadowComparator
import com.openbank.account.application.usecase.ProductShadowService
import com.openbank.account.application.usecase.ProductShadowSources
import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.IrSigningException
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The opening shadow end to end over in-memory ports (ADR-0352 §6, §9): what it COUNTS is the contract the
 * shared ProductShadow* alert rules read, so each test asserts the series, not only the stored outcome.
 * Negative cases first.
 */
class ProductShadowServiceTest {

    private val registry = SimpleMeterRegistry()

    private class World(vararg openings: ShadowLegacyOpening) :
        ProductShadowQueuePort,
        ShadowLegacySourcePort {
        val rows = openings.associateBy { it.accountId }
        val pending = ArrayList<QueuedShadowInput>()
        val completed = LinkedHashMap<UUID, ShadowCompletion>()
        val retried = LinkedHashMap<UUID, String>()
        private val queued = HashSet<UUID>()

        override suspend fun intake(lookbackDays: Long, limit: Int): Int {
            val fresh = rows.keys.filter { it !in queued }.take(limit)
            fresh.forEach { account ->
                queued += account
                pending += QueuedShadowInput(UUID.randomUUID(), account, 0)
            }
            return fresh.size
        }
        override suspend fun claim(limit: Int) = pending.take(limit).also { pending.removeAll(it) }
        override suspend fun complete(id: UUID, completion: ShadowCompletion) {
            completed[id] = completion
        }
        override suspend fun retryLater(id: UUID, outcome: String) {
            retried[id] = outcome
        }
        override suspend fun load(accountId: UUID) = rows[accountId]
    }

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String) = rows[revisionId]
        override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
    }

    private fun service(
        world: World,
        fetch: (String) -> StoredRevisionIr = { ShadowFixtures.signed(it) },
        verifier: IrSignatureVerifierPort? = ShadowFixtures.signer,
    ) = ProductShadowService(
        ProductShadowSources(
            world,
            world,
            Copies(),
            object : CatalogRevisionIrPort {
                override suspend fun fetch(revisionId: String) = fetch(revisionId)
            },
        ),
        verifier,
        OpeningShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        ProductShadowRecorder(registry, "account"),
        registry,
    )

    private fun count(name: String, vararg tags: String) = registry.find(name).tags(*tags).counter()?.count() ?: 0.0

    private fun drain(svc: ProductShadowService): Int = runBlocking {
        svc.intake(lookbackDays = 35, limit = 100)
        svc.runOnce(100)
    }

    @Test
    fun `the series names are the shared family the alert rules read`() {
        assertThat(ProductShadowRecorder.INPUTS).isEqualTo("openbank_product_shadow_inputs_total")
        assertThat(ProductShadowRecorder.COMPARED).isEqualTo("openbank_product_shadow_compared_total")
        assertThat(ProductShadowRecorder.DIVERGED).isEqualTo("openbank_product_shadow_diverged_total")
        assertThat(ProductShadowRecorder.NOT_COMPARABLE).isEqualTo("openbank_product_shadow_not_comparable_total")
    }

    @Test
    fun `verification disabled compares nothing and is counted as its own reason, never agreement`() {
        val world = World(ShadowFixtures.opening(), ShadowFixtures.opening())
        drain(service(world, verifier = null))

        assertThat(count(ProductShadowRecorder.INPUTS, "consumer", "account")).isEqualTo(2.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
        assertThat(
            count(ProductShadowRecorder.NOT_COMPARABLE, "consumer", "account", "reason", "verification_disabled"),
        )
            .isEqualTo(2.0)
        assertThat(world.completed.values.map { it.outcome }).containsOnly("VERIFICATION_DISABLED")
    }

    @Test
    fun `a signature the verifier rejects is counted as verification_failed and never compared`() {
        val world = World(ShadowFixtures.opening())
        val otherKey = HmacIrSigner("another-test-only-secret".toByteArray(), "product-ir-publish")
        drain(service(world, verifier = otherKey))

        assertThat(world.completed.values.single().outcome).isEqualTo("VERIFICATION_FAILED")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verification_failed")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
    }

    @Test
    fun `a verifier that cannot answer is retried, not counted as a verdict`() {
        val world = World(ShadowFixtures.opening())
        drain(service(world, verifier = { _, _ -> throw IrSigningException("verifier unreachable") }))
        assertThat(world.completed).isEmpty()
        assertThat(world.retried.values).containsExactly("VERIFIER_UNAVAILABLE")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verifier_unavailable")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
    }

    @Test
    fun `a copy that is not the account's pinned revision is never compared`() {
        val wrongContent = ShadowFixtures.opening()
        val wrongRevision = ShadowFixtures.opening()
        val world = World(wrongContent, wrongRevision)
        drain(
            service(world, { id ->
                when (id) {
                    wrongContent.pin.revisionId.toString() -> ShadowFixtures.signed(
                        id,
                    ).copy(contentHash = "d".repeat(64))
                    else -> ShadowFixtures.signed(UUID.randomUUID().toString()).copy(revisionId = id)
                }
            }),
        )
        assertThat(world.completed.values.map { it.outcome }).containsOnly("PIN_MISMATCH")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "verification_failed")).isEqualTo(2.0)
    }

    @Test
    fun `an unmappable construct is counted not-comparable, never agreement`() {
        // The IR is a EUR product; an account opened in CZK under it cannot be re-decided faithfully.
        val world = World(ShadowFixtures.opening(currency = "CZK"))
        drain(service(world))
        assertThat(world.completed.values.single().outcome).isEqualTo("RULE_UNMAPPED")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "rule_unmapped")).isEqualTo(1.0)
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
    }

    @Test
    fun `a pin without IR is counted no_ir and the catalog is never asked`() {
        val world = World(ShadowFixtures.opening(irHash = null))
        drain(service(world, { error("catalog must not be called") }))
        assertThat(world.completed.values.single().outcome).isEqualTo("NO_IR")
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "no_ir")).isEqualTo(1.0)
    }

    @Test
    fun `an unavailable catalog is retried, not completed`() {
        val world = World(ShadowFixtures.opening())
        drain(service(world, { throw CatalogRevisionUnavailableException("down") }))
        assertThat(world.completed).isEmpty()
        assertThat(world.retried.values).containsExactly("REVISION_UNAVAILABLE")
    }

    @Test
    fun `no openings leaves every shadow series absent`() {
        assertThat(drain(service(World()))).isZero()
        assertThat(registry.meters.filter { it.id.name.startsWith("openbank_product_shadow") }).isEmpty()
    }

    @Test
    fun `the reference revision agrees with the legacy allow, per onOpen rule`() {
        val world = World(ShadowFixtures.opening())
        drain(service(world))

        assertThat(world.completed.values.single().outcome).isEqualTo("AGREED")
        for (rule in listOf("open.schedule-fee", "open.welcome")) {
            assertThat(
                count(
                    ProductShadowRecorder.COMPARED,
                    "consumer",
                    "account",
                    "product",
                    "CURRENT-ACCOUNT",
                    "rule_id",
                    rule,
                ),
            ).isEqualTo(1.0)
        }
        assertThat(registry.find(ProductShadowRecorder.DIVERGED).counter()).isNull()
    }
}
