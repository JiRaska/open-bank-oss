// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.shadow

import com.openbank.lending.application.port.out.CatalogRevisionIrPort
import com.openbank.lending.application.port.out.ErasedFacts
import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.application.port.out.RevisionIrCopyPort
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.domain.model.ProductIrIdentity
import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.Uni
import java.time.Duration
import java.util.UUID

/** A signed loan IR and the shadow's ports in memory. */
object ShadowFixtures {
    const val SECRET = "test-only-ir-signing-secret-not-for-production"
    const val PRODUCT = "LOAN-SHADOW"
    val signer = HmacIrSigner(SECRET.toByteArray(), "product-ir-publish")

    /** [order] is the IR's allocation order; [firstRule] an optional rule before the repayment rule. */
    fun ir(order: String = "FEES,PENALTY,INTEREST,PRINCIPAL", firstRule: String = "", currency: String = "EUR") =
        """{"irVersion":2,"productCode":"$PRODUCT","currency":"$currency","repayment":{"ruleId":"repayment.order",""" +
            """"allocationOrder":[${order.split(',').joinToString(",") { "\"$it\"" }}]},"hooks":{"prePosting":""" +
            """[$firstRule{"ruleId":"pre.allocate","action":{"type":"ALLOCATE_REPAYMENT"}}]}}"""

    fun parse(ir: String): ProductRevisionIr = ProductIrParser.parse(ir)

    fun signed(revisionId: UUID, ir: String = ir()): SignedRevisionIr {
        val parsed = parse(ir)
        val identity = RevisionIdentity(parsed.productCode, revisionId, 1, parsed.irVersion, parsed.revisionHash)
        return SignedRevisionIr(identity, ir, signer.sign(identity))
    }

    fun pin(copy: SignedRevisionIr) = ProductIrPin.signed(
        ProductIrIdentity(
            copy.identity.productCode,
            copy.identity.revisionId,
            copy.identity.revisionNumber,
            copy.identity.irVersion,
            copy.identity.revisionHash,
        ),
    )
}

/** Claims are fenced as in the database: a write lands only with the token the row was claimed with. */
class InMemoryShadowQueue : RepaymentShadowQueuePort {
    val pending = linkedMapOf<UUID, QueuedRepaymentShadow>()
    val captured = mutableListOf<RepaymentShadowInput>()
    val completed = linkedMapOf<UUID, RepaymentShadowCompletion>()
    val retried = mutableListOf<String>()
    var failure: RuntimeException? = null

    /** Thrown by every write of an outcome. */
    var writeFailure: Exception? = null
    var touchFailure: Exception? = null

    /** What [enqueue] answers instead of storing anything. */
    var stuck: Uni<Boolean>? = null
    private val claimed = mutableSetOf<UUID>()

    override fun enqueue(input: RepaymentShadowInput): Uni<Boolean> {
        stuck?.let { return it }
        failure?.let { return Uni.createFrom().failure(it) }
        if (captured.any { it.id == input.id }) return Uni.createFrom().item(false)
        captured += input
        pending[input.id] = QueuedRepaymentShadow(input.id, input, 0, UUID.randomUUID())
        return Uni.createFrom().item(true)
    }

    override suspend fun claim(limit: Int) = pending.values.filter { it.id !in claimed }.take(limit).map { row ->
        claimed += row.id
        row.copy(claimToken = UUID.randomUUID()).also { pending[row.id] = it }
    }

    /** The lease of every claim runs out. */
    fun expireLeases() {
        claimed.forEach { id -> pending.computeIfPresent(id) { _, row -> row.copy(attempts = row.attempts + 1) } }
        claimed.clear()
    }

    private fun holds(item: QueuedRepaymentShadow) =
        item.id in claimed && pending[item.id]?.claimToken == item.claimToken

    override suspend fun touch(item: QueuedRepaymentShadow): Boolean {
        touchFailure?.let { throw it }
        return holds(item)
    }

    override suspend fun complete(item: QueuedRepaymentShadow, completion: RepaymentShadowCompletion): Boolean {
        writeFailure?.let { throw it }
        if (!holds(item)) return false
        claimed -= item.id
        pending.remove(item.id)
        completed[item.id] = completion
        return true
    }

    override suspend fun retryLater(item: QueuedRepaymentShadow, outcome: String): Boolean {
        writeFailure?.let { throw it }
        if (!holds(item)) return false
        claimed -= item.id
        pending[item.id] = item.copy(attempts = item.attempts + 1)
        retried += outcome
        return true
    }

    var erased = ErasedFacts(0, 0)
    override suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int) = erased

    override suspend fun purgeFinished(maxAge: Duration, limit: Int) = 0
}

class InMemoryRevisionCopies : RevisionIrCopyPort {
    val rows = mutableMapOf<UUID, SignedRevisionIr>()
    override suspend fun find(revisionId: UUID) = rows[revisionId]
    var storeFailure: Exception? = null

    override suspend fun store(copy: SignedRevisionIr): SignedRevisionIr {
        storeFailure?.let { throw it }
        return rows.getOrPut(copy.identity.revisionId) { copy }
    }

    override suspend fun firstDualRevisionNumber(productCode: String): Long? = null
}

class FakeRevisionCatalog : CatalogRevisionIrPort {
    val revisions = mutableMapOf<UUID, SignedRevisionIr>()
    var failure: Exception? = null
    var calls = 0

    /** Runs once, in the middle of the next fetch. */
    var during: (suspend () -> Unit)? = null

    override suspend fun fetch(revisionId: UUID): SignedRevisionIr {
        calls++
        during?.let {
            during = null
            it()
        }
        failure?.let { throw it }
        return revisions.getValue(revisionId)
    }
}
