// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.shadow

import com.openbank.lending.application.port.out.CatalogRevisionIrPort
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

    /** [order] is the IR's allocation order; [condition] an optional predicate on its repayment rule. */
    fun ir(order: String = "FEES,PENALTY,INTEREST,PRINCIPAL", condition: String = "", currency: String = "EUR") =
        """{"irVersion":2,"productCode":"$PRODUCT","currency":"$currency","repayment":{"ruleId":"repayment.order",""" +
            """"allocationOrder":[${order.split(',').joinToString(",") { "\"$it\"" }}]},"hooks":{"prePosting":""" +
            """[{"ruleId":"pre.allocate",$condition"action":{"type":"ALLOCATE_REPAYMENT"}}]}}"""

    fun parse(ir: String): ProductRevisionIr = ProductIrParser.parse(ir)

    fun signed(revisionId: UUID, ir: String = ir()): SignedRevisionIr {
        val parsed = parse(ir)
        val identity = RevisionIdentity(parsed.productCode, revisionId, 1, parsed.irVersion, parsed.revisionHash)
        return SignedRevisionIr(identity, ir, signer.sign(identity))
    }

    fun pin(copy: SignedRevisionIr) = ProductIrPin(
        ProductIrIdentity(
            copy.identity.productCode,
            copy.identity.revisionId,
            copy.identity.revisionNumber,
            copy.identity.irVersion,
            copy.identity.revisionHash,
        ),
    )
}

class InMemoryShadowQueue : RepaymentShadowQueuePort {
    val pending = linkedMapOf<UUID, QueuedRepaymentShadow>()
    val captured = mutableListOf<RepaymentShadowInput>()
    val completed = linkedMapOf<UUID, RepaymentShadowCompletion>()
    val retried = mutableListOf<String>()
    var failure: RuntimeException? = null

    override fun enqueue(input: RepaymentShadowInput): Uni<Boolean> {
        failure?.let { return Uni.createFrom().failure(it) }
        if (captured.any { it.id == input.id }) return Uni.createFrom().item(false)
        captured += input
        pending[input.id] = QueuedRepaymentShadow(input.id, input, 0)
        return Uni.createFrom().item(true)
    }

    override suspend fun claim(limit: Int) = pending.values.take(limit)

    override suspend fun complete(id: UUID, completion: RepaymentShadowCompletion) {
        pending.remove(id)
        completed[id] = completion
    }

    override suspend fun retryLater(id: UUID, outcome: String) {
        pending.computeIfPresent(id) { _, row -> row.copy(attempts = row.attempts + 1) }
        retried += outcome
    }

    override suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int) = 0
}

class InMemoryRevisionCopies : RevisionIrCopyPort {
    val rows = mutableMapOf<UUID, SignedRevisionIr>()
    override suspend fun find(revisionId: UUID) = rows[revisionId]
    override suspend fun store(copy: SignedRevisionIr) = rows.getOrPut(copy.identity.revisionId) { copy }
    override suspend fun firstDualRevisionNumber(productCode: String): Long? = null
}

class FakeRevisionCatalog : CatalogRevisionIrPort {
    val revisions = mutableMapOf<UUID, SignedRevisionIr>()
    var failure: RuntimeException? = null
    var calls = 0

    override suspend fun fetch(revisionId: UUID): SignedRevisionIr {
        calls++
        failure?.let { throw it }
        return revisions.getValue(revisionId)
    }
}
