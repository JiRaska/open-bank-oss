// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.shadow

import com.openbank.interest.application.port.out.CatalogRevisionIrPort
import com.openbank.interest.application.port.out.PinnedRevisionRef
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.application.port.out.RevisionIrCopyPort
import com.openbank.interest.application.port.out.StoredRevisionIr
import com.openbank.interest.application.usecase.InterestIrDecider
import com.openbank.interest.application.usecase.InterestIrDecisionService
import com.openbank.interest.application.usecase.InterestShadowComparator
import com.openbank.interest.application.usecase.InterestShadowResult
import com.openbank.interest.application.usecase.VerifiedRevisionResolver
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * ADR-0352 §9 phase 3 switch for interest: the pinned revision's verified IR decides the accrual and the
 * capitalised gross, read from a preload made off the posting path. What the IR does not govern stays
 * legacy (null); what it governs and cannot decide refuses — it is never answered with a legacy amount.
 */
class InterestIrDecisionServiceTest {

    private val revisionId = UUID.randomUUID()
    private val configId = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val comparator = InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic))

    private class Pins(var ref: PinnedRevisionRef?) : PinnedRevisionRefPort {
        override fun find(accountId: UUID, productId: String, currency: String): Uni<PinnedRevisionRef?> =
            Uni.createFrom().item(ref)

        override suspend fun pinnedRevisions(limit: Int) = listOfNotNull(ref)
    }

    private class Copies : RevisionIrCopyPort {
        val rows = mutableMapOf<String, StoredRevisionIr>()
        override suspend fun find(revisionId: String) = rows[revisionId]
        override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
    }

    private fun signed(id: String): StoredRevisionIr {
        val identity = ShadowFixtures.identity(id)
        return StoredRevisionIr(
            id,
            true,
            identity.revisionHash,
            ShadowFixtures.SAVINGS_CZK,
            ShadowFixtures.signer.sign(identity),
            identity = identity,
            contentHash = ShadowFixtures.CONTENT_HASH,
        )
    }

    private fun service(pins: Pins, verifier: IrSignatureVerifierPort? = ShadowFixtures.signer) =
        InterestIrDecisionService(
            pins,
            VerifiedRevisionResolver(
                Copies(),
                object : CatalogRevisionIrPort {
                    override suspend fun fetch(revisionId: String) = signed(revisionId)
                },
                verifier,
            ),
            InterestIrDecider(comparator),
        )

    private fun pinned(hash: String = ShadowFixtures.CONTENT_HASH, config: UUID? = configId) =
        Pins(PinnedRevisionRef(revisionId, hash, config))

    private val request = AccrualRequest(account, "savings", BigDecimal("100000.00"), "CZK", LocalDate.of(2028, 2, 29))

    private fun accrual(svc: InterestIrDecisionService, config: UUID = configId) =
        svc.accrualAmount(request, config).await().indefinitely()

    @Test
    fun `a pinned accrual is decided by the preloaded IR, and the shadow agrees with that amount`(): Unit =
        runBlocking {
            val svc = service(pinned())
            assertThat(svc.preload()).isEqualTo(1)
            val amount = accrual(svc)!!
            assertThat(amount.signum()).isPositive()
            val held = comparator.compare(
                ShadowFixtures.parse(),
                ShadowFixtures.accrual("100000.00", amount.toPlainString(), revisionId = revisionId.toString()),
            ).single() as InterestShadowResult.Compared
            assertThat(held.diverged).isFalse()
        }

    @Test
    fun `before the preload, and after a failed verification, a pinned accrual refuses and is never legacy`(): Unit =
        runBlocking {
            assertThatThrownBy { accrual(service(pinned())) }
                .isInstanceOf(ProductIrDecisionRefusedException::class.java)
                .hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
            val unverified = service(pinned(), verifier = null)
            assertThat(unverified.preload()).isZero()
            assertThatThrownBy { accrual(unverified) }.hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
            // A pin whose content hash is not the copy's is never loaded either.
            val wrongHash = service(pinned(hash = "d".repeat(64)))
            assertThat(wrongHash.preload()).isZero()
            assertThatThrownBy { accrual(wrongHash) }.hasMessageContaining(InterestIrDecisionService.NOT_PRELOADED)
        }

    @Test
    fun `an operator override or an unpinned account is not the revision's decision and stays legacy`(): Unit =
        runBlocking {
            val svc = service(pinned())
            svc.preload()
            assertThat(accrual(svc, config = UUID.randomUUID())).isNull()
            assertThat(accrual(service(Pins(null)))).isNull()
        }

    @Test
    fun `the capitalised gross of a pinned account is the IR's, rounded to the currency`(): Unit = runBlocking {
        val svc = service(pinned())
        svc.preload()
        val gross = svc.capitalisationGross(
            account,
            "savings",
            "CZK",
            LocalDate.of(2028, 2, 29),
            BigDecimal("12.345678"),
        )
            .await().indefinitely()!!
        assertThat(gross).isEqualByComparingTo("12.35")
    }
}
