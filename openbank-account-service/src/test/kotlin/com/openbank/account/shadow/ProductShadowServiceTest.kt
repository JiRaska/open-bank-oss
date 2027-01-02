// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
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
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.IrSigningException
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

private const val LAST_LOST = "openbank_product_shadow_last_evidence_lost_timestamp_seconds"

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
        override suspend fun complete(item: QueuedShadowInput, completion: ShadowCompletion): Boolean {
            completeHook(completion)
            if (item.id in lost) return false
            completed[item.id] = completion
            return true
        }
        override suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean {
            retryHook()
            if (item.id in lost) return false
            retried[item.id] = outcome
            return true
        }
        override suspend fun load(accountId: UUID): ShadowLegacyOpening? {
            loads += accountId
            return loadHook(accountId) ?: rows[accountId]
        }
        override suspend fun purgeDone(retentionDays: Long) = 0
        override suspend fun touch(item: QueuedShadowInput): Boolean {
            touched += item.id
            touchHook()
            return item.id !in lostBeforeTouch
        }

        val touched = ArrayList<UUID>()
        val loads = ArrayList<UUID>()
        var touchHook: () -> Unit = {}

        /** Rows another claimer took over before this claim renewed its lease. */
        val lostBeforeTouch = HashSet<UUID>()

        /** Rows another claimer took over while this claim was processing them. */
        val lost = HashSet<UUID>()

        var loadHook: (UUID) -> ShadowLegacyOpening? = { null }
        var completeHook: (ShadowCompletion) -> Unit = {}
        var retryHook: () -> Unit = {}
    }

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        var finds = 0
        override suspend fun find(revisionId: String): StoredRevisionIr? {
            finds++
            return rows[revisionId]
        }

        /** This many writes fail before the store works. */
        var failStores = 0
        override suspend fun store(copy: StoredRevisionIr): StoredRevisionIr {
            if (failStores-- > 0) error("database down")
            return rows.getOrPut(copy.revisionId) { copy }
        }
        override suspend fun firstDualRevisionNumber(productCode: String) =
            rows.values.filter { it.mlDsa != null && it.identity?.productCode == productCode }
                .minOfOrNull { it.identity!!.revisionNumber }
    }

    private fun service(
        world: World,
        fetch: (String) -> StoredRevisionIr = { ShadowFixtures.signed(it) },
        verifier: IrSignatureVerifierPort? = ShadowFixtures.signer,
        copies: Copies = Copies(),
    ) = ProductShadowService(
        ProductShadowSources(
            world,
            world,
            copies,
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

    /** Unix time the evidence was last lost for [cause]; fails if the series is absent (absent is not 0). */
    private fun lastLost(cause: String): Double {
        val gauge = registry.find(LAST_LOST).tags("cause", cause).gauge()
        assertThat(gauge).describedAs("evidence lost series for %s", cause).isNotNull()
        return gauge!!.value()
    }

    @Test
    fun `every series the alert rules read is registered at zero before the first input`() {
        service(World())

        assertThat(registry.find(ProductShadowRecorder.INPUTS).counters().map { it.count() }).containsExactly(0.0)
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().map { it.id.getTag("reason") })
            .containsExactlyInAnyOrder(
                "no_ir",
                "revision_unavailable",
                "verification_disabled",
                "verification_failed",
                "verifier_unavailable",
                "rule_unmapped",
                "ir_evaluation_failed",
                "input_unknown",
            )
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().sumOf { it.count() }).isZero()
        val losses = registry.find(LAST_LOST).gauges()
        assertThat(losses.map { it.id.getTag("cause") to it.value() }).containsExactlyInAnyOrder(
            "claim_exhausted" to 0.0,
            "persist_failed" to 0.0,
            "lost_lease" to 0.0,
            "revision_unavailable_exhausted" to 0.0,
            "verifier_unavailable_exhausted" to 0.0,
            "transient_failure_exhausted" to 0.0,
        )
    }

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
    fun `verification disabled never asks the catalog`() {
        val world = World(ShadowFixtures.opening())
        drain(service(world, { error("catalog must not be called with verification disabled") }, verifier = null))
        assertThat(world.completed.values.single().outcome).isEqualTo("VERIFICATION_DISABLED")
    }

    @Test
    fun `a transient failure reading the opening is retried, never recorded as an IR verdict`() {
        val world = World(ShadowFixtures.opening())
        world.loadHook = { error("pool timeout") }
        drain(service(world))
        assertThat(world.completed).isEmpty()
        assertThat(world.retried.values).containsExactly(ProductShadowService.TRANSIENT_FAILURE)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "ir_evaluation_failed")).isZero()
    }

    @Test
    fun `a queue write that fails emits no comparison and does not stop the batch`() {
        val first = ShadowFixtures.opening()
        val second = ShadowFixtures.opening()
        val world = World(first, second)
        var calls = 0
        world.completeHook = { if (calls++ == 0) error("value too long for rule_id") }
        drain(service(world))

        assertThat(world.completed.values.map { it.outcome }).containsExactly("AGREED")
        // Only the written row is counted: each onOpen rule once, not twice.
        assertThat(count(ProductShadowRecorder.COMPARED, "rule_id", "open.welcome")).isEqualTo(1.0)
        assertThat(count(ProductShadowService.PERSIST_FAILED, "consumer", "account")).isEqualTo(1.0)
        assertThat(lastLost("persist_failed")).isPositive()
        assertThat(count(ProductShadowService.COMPLETED, "outcome", "AGREED")).isEqualTo(1.0)
    }

    @Test
    fun `a retry write that fails is counted and the batch continues`() {
        val world = World(ShadowFixtures.opening(), ShadowFixtures.opening())
        world.retryHook = { error("connection reset") }
        drain(service(world, { throw CatalogRevisionUnavailableException("down") }))
        assertThat(count(ProductShadowService.PERSIST_FAILED, "consumer", "account")).isEqualTo(2.0)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "revision_unavailable")).isZero()
    }

    @Test
    fun `a row reclaimed too often is completed as exhausted without being processed`() {
        val world = World(ShadowFixtures.opening())
        runBlocking { world.intake(35, 10) }
        val item = world.pending.removeAt(0)
        world.pending += item.copy(attempts = ProductShadowService.MAX_ATTEMPTS)
        runBlocking { service(world, { error("must not be processed") }).runOnce(10) }
        assertThat(world.completed.values.single().outcome).isEqualTo(ProductShadowService.CLAIM_EXHAUSTED)
        assertThat(count(ProductShadowService.COMPLETED, "outcome", "CLAIM_EXHAUSTED")).isEqualTo(1.0)
        assertThat(lastLost("claim_exhausted")).isPositive()
        assertThat(lastLost("transient_failure_exhausted")).isZero()
    }

    private fun noComparisonMetrics() {
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
        assertThat(registry.find(ProductShadowRecorder.NOT_COMPARABLE).counters().sumOf { it.count() }).isZero()
        assertThat(registry.find(ProductShadowService.COMPLETED).counter()).isNull()
    }

    @Test
    fun `a failed lease renewal is retried, logged and counted, and the item is never processed`() {
        val world = World(ShadowFixtures.opening(), ShadowFixtures.opening())
        world.touchHook = { error("connection reset") }
        val copies = Copies()
        var fetches = 0
        drain(
            service(world, {
                fetches++
                ShadowFixtures.signed(it)
            }, copies = copies),
        )

        assertThat(world.touched).hasSize(2)
        assertThat(world.loads).isEmpty()
        assertThat(copies.finds).isZero()
        assertThat(fetches).isZero()
        assertThat(world.retried.values).containsOnly(ProductShadowService.TRANSIENT_FAILURE)
        assertThat(count(ProductShadowService.TOUCH_FAILED, "consumer", "account")).isEqualTo(2.0)
        noComparisonMetrics()
    }

    @Test
    fun `an item whose lease another claimer took over is skipped - nothing processed, written or emitted`() {
        val world = World(ShadowFixtures.opening())
        runBlocking { world.intake(35, 10) }
        world.lostBeforeTouch += world.pending.single().id
        val copies = Copies()
        var fetches = 0
        runBlocking {
            service(world, {
                fetches++
                ShadowFixtures.signed(it)
            }, copies = copies).runOnce(10)
        }

        assertThat(world.loads).isEmpty()
        assertThat(copies.finds).isZero()
        assertThat(fetches).isZero()
        assertThat(world.completed).isEmpty()
        assertThat(world.retried).isEmpty()
        assertThat(count(ProductShadowService.LOST_LEASE, "consumer", "account")).isEqualTo(1.0)
        assertThat(lastLost("lost_lease")).isPositive()
        noComparisonMetrics()
    }

    @Test
    fun `a completion the claim token no longer permits emits no metrics and counts a lost lease`() {
        val world = World(ShadowFixtures.opening())
        runBlocking { world.intake(35, 10) }
        world.lost += world.pending.single().id
        runBlocking { service(world).runOnce(10) }

        assertThat(world.completed).isEmpty()
        assertThat(count(ProductShadowService.LOST_LEASE, "consumer", "account")).isEqualTo(1.0)
        assertThat(lastLost("lost_lease")).isPositive()
        noComparisonMetrics()
    }

    @Test
    fun `an opening whose last attempt fails ends as exhausted and records the lost evidence`() {
        val world = World(ShadowFixtures.opening())
        runBlocking { world.intake(35, 10) }
        world.pending += world.pending.removeAt(0).copy(attempts = ProductShadowService.MAX_ATTEMPTS - 1)
        runBlocking { service(world, { throw CatalogRevisionUnavailableException("down") }).runOnce(10) }

        assertThat(world.completed.values.single().outcome).isEqualTo("REVISION_UNAVAILABLE_EXHAUSTED")
        assertThat(lastLost("revision_unavailable_exhausted")).isPositive()
    }

    @Test
    fun `an unknown revision (404) is completed, not retried`() {
        val world = World(ShadowFixtures.opening())
        drain(service(world, { throw CatalogRevisionNotFoundException("gone") }))
        assertThat(world.retried).isEmpty()
        assertThat(world.completed.values.single().outcome).isEqualTo(ProductShadowService.REVISION_NOT_FOUND)
    }

    @Test
    fun `a body that failed verification is not kept for a later load of the same revision`() {
        val revision = UUID.randomUUID()
        val world = World(ShadowFixtures.opening(revisionId = revision), ShadowFixtures.opening(revisionId = revision))
        val good = ShadowFixtures.signed(revision.toString())
        val forged = good.copy(signature = good.signature!!.copy(signature = "AAAA"))
        val copies = Copies()
        var fetches = 0
        drain(service(world, { if (fetches++ == 0) forged else good }, copies = copies))

        assertThat(world.completed.values.map { it.outcome }).containsExactly("VERIFICATION_FAILED", "AGREED")
        assertThat(copies.rows.values.single()).isEqualTo(good)
    }

    @Test
    fun `an opening that no longer exists is completed and counted as input_unknown`() {
        val world = World()
        world.pending += QueuedShadowInput(UUID.randomUUID(), UUID.randomUUID(), 0)
        runBlocking { service(world).runOnce(10) }
        assertThat(world.completed.values.single().outcome).isEqualTo(ProductShadowService.SOURCE_MISSING)
        assertThat(count(ProductShadowRecorder.NOT_COMPARABLE, "reason", "input_unknown")).isEqualTo(1.0)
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
    fun `no openings counts nothing and leaves compared absent`() {
        assertThat(drain(service(World()))).isZero()
        assertThat(registry.find(ProductShadowRecorder.COMPARED).counter()).isNull()
        val shadow = registry.meters.filter { it.id.name.startsWith("openbank_product_shadow") }
        assertThat(shadow.flatMap { it.measure() }.map { it.value }).containsOnly(0.0)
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

    /** ADR-0403 D5 (#18533): the service itself must hand the stored ML-DSA half to the verifier. */
    @Test
    fun `a dual-required revision is compared with its ML-DSA half and refused without it`() {
        val v2 = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "v2")
        val mlDsa = LocalMlDsaIrSigner("ml-dsa")
        val verifier = ConsumerIrSignatureVerifier(mapOf("v2" to v2), mapOf("ml-dsa" to mlDsa.publicKey), setOf("v2"))
        fun dual(id: String, withHalf: Boolean): StoredRevisionIr {
            val stored = ShadowFixtures.signed(id)
            val identity = stored.identity!!
            return stored.copy(
                signature = v2.sign(identity),
                mlDsa = if (withHalf) mlDsa.signMlDsa(identity) else null,
            )
        }
        fun outcome(withHalf: Boolean): String {
            val world = World(ShadowFixtures.opening())
            drain(service(world, { id -> dual(id, withHalf) }, verifier))
            return world.completed.values.single().outcome
        }
        assertThat(outcome(withHalf = true)).isEqualTo("AGREED")
        assertThat(outcome(withHalf = false)).isEqualTo("VERIFICATION_FAILED")
    }

    /** ADR-0403 D5: the cutover comes from the stored copies, so a fresh pod (new service, new verifier) keeps it. */
    @Test
    fun `after a restart a later legacy-key revision of a dual product is still refused`() {
        val legacy = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "legacy")
        val v2 = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "v2")
        val mlDsa = LocalMlDsaIrSigner("ml-dsa")
        fun freshVerifier() = ConsumerIrSignatureVerifier(
            mapOf("legacy" to legacy, "v2" to v2),
            mapOf("ml-dsa" to mlDsa.publicKey),
            setOf("v2"),
            setOf("legacy"),
        )
        fun run(copies: Copies, number: Long, sign: (StoredRevisionIr) -> StoredRevisionIr): String {
            val base = ShadowFixtures.opening()
            val world = World(base.copy(pin = base.pin.copy(revisionNumber = number)))
            val fetch = { id: String ->
                val stored = ShadowFixtures.signed(id)
                sign(stored.copy(identity = stored.identity!!.copy(revisionNumber = number)))
            }
            drain(service(world, fetch, freshVerifier(), copies))
            return world.completed.values.single().outcome
        }
        val classicalOnly = { c: StoredRevisionIr -> c.copy(signature = legacy.sign(c.identity!!)) }
        val store = Copies()

        assertThat(run(Copies(), 2, classicalOnly)).isEqualTo("AGREED")
        assertThat(
            run(store, 1) { it.copy(signature = v2.sign(it.identity!!), mlDsa = mlDsa.signMlDsa(it.identity!!)) },
        ).isEqualTo("AGREED")
        assertThat(run(store, 2, classicalOnly)).isEqualTo("VERIFICATION_FAILED")
    }

    @Test
    fun `after a failed write, a different second answer is verified itself and never stored`() {
        val first = ShadowFixtures.opening()
        val world = World(first, first.copy(accountId = UUID.randomUUID()))
        val good = ShadowFixtures.signed(first.pin.revisionId.toString())
        val forger = HmacIrSigner("another-secret-of-sufficient-length".toByteArray(), good.signature!!.keyId)
        val answers = ArrayDeque(listOf(good, good.copy(signature = forger.sign(good.identity!!))))
        val copies = Copies().apply { failStores = 1 }
        drain(service(world, { answers.removeFirst() }, copies = copies))
        assertThat(world.retried.values).containsExactly(ProductShadowService.TRANSIENT_FAILURE)
        assertThat(world.completed.values.single().outcome).isEqualTo("VERIFICATION_FAILED")
        assertThat(copies.rows).describedAs("an unverified copy is never stored").isEmpty()
    }
}
