// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.restriction

import com.openbank.libs.domain.money.CurrencyCode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class RestrictionTest {
    private val account = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val czk = CurrencyCode.CZK
    private val pocket = RestrictionScope.Pocket(account, czk)

    private fun hold(
        amount: RestrictionAmount? = RestrictionAmount.Limited(BigDecimal("1000.00"), czk),
        protectedAmount: RestrictionAmount.Limited? = null,
        revision: Long = 1,
        disposition: RestrictionDisposition = RestrictionDisposition.HOLD,
        id: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
        scope: RestrictionScope = pocket,
        kind: LegalKind = LegalKind.ENFORCEMENT,
        digest: String = "a".repeat(64),
        source: RestrictionSource = RestrictionSource.LEGAL,
    ) = Restriction(
        RestrictionIdentity(id, source, scope, kind.takeIf { source == RestrictionSource.LEGAL }),
        revision,
        disposition,
        amount,
        protectedAmount,
        if (source == RestrictionSource.AML ||
            kind == LegalKind.CRIMINAL_SEIZURE
        ) {
            TippingOffClass.RESTRICTED
        } else {
            TippingOffClass.NONE
        },
        digest,
    )

    private fun release(revision: Long = 2) =
        hold(amount = null, revision = revision, disposition = RestrictionDisposition.RELEASE, digest = "b".repeat(64))

    // --- revision fence -------------------------------------------------------------------------

    @Test
    fun `first snapshot applies, identical redelivery is a duplicate`() {
        assertThat(RevisionGuard.evaluate(null, hold())).isEqualTo(RevisionOutcome.APPLY)
        assertThat(RevisionGuard.evaluate(hold(), hold())).isEqualTo(RevisionOutcome.DUPLICATE)
    }

    @Test
    fun `an amount read back at another scale is a duplicate, not a conflict`() {
        val stored = hold(amount = RestrictionAmount.Limited(BigDecimal("1000.0000"), czk))
        assertThat(RevisionGuard.evaluate(stored, hold())).isEqualTo(RevisionOutcome.DUPLICATE)
        assertThat(stored.amount.hashCode()).isEqualTo(hold().amount.hashCode())
        assertThat(stored.amount.toString()).contains("1000")
        assertThat(
            RestrictionAmount.Limited(BigDecimal("1"), czk),
        ).isNotEqualTo(RestrictionAmount.Limited(BigDecimal("1"), CurrencyCode.EUR))
    }

    @Test
    fun `older revision is stale and cannot undo a newer release`() {
        assertThat(RevisionGuard.evaluate(release(), hold())).isEqualTo(RevisionOutcome.STALE)
        assertThat(RevisionGuard.evaluate(hold(), release())).isEqualTo(RevisionOutcome.APPLY)
    }

    @Test
    fun `same revision with different content is a conflict`() {
        assertThat(RevisionGuard.evaluate(hold(), hold(digest = "c".repeat(64)))).isEqualTo(RevisionOutcome.CONFLICT)
    }

    @Test
    fun `a higher revision cannot change scope, source or legal kind`() {
        val current = hold()
        val moved = listOf(
            hold(revision = 2, scope = RestrictionScope.Pocket(UUID.randomUUID(), czk)),
            hold(revision = 2, kind = LegalKind.INSOLVENCY),
            current.copy(
                identity = current.identity.copy(source = RestrictionSource.FRAUD, legalKind = null),
                revision = 2,
            ),
        )
        moved.forEach { assertThat(RevisionGuard.evaluate(current, it)).isEqualTo(RevisionOutcome.CONFLICT) }
    }

    // --- hold / release pairing -----------------------------------------------------------------

    @Test
    fun `release before hold keeps its tombstone, every delivery order converges`() {
        val deliveries = listOf(hold(), release(), hold(), release())
        permutations(deliveries).forEach { order ->
            var stored: Restriction? = null
            order.forEach { if (RevisionGuard.evaluate(stored, it) == RevisionOutcome.APPLY) stored = it }
            assertThat(stored).isEqualTo(release())
            assertThat(stored!!.active).isFalse()
        }
    }

    @Test
    fun `a release under another legal kind is a conflict, not a lift`() {
        val foreign =
            hold(amount = null, revision = 2, disposition = RestrictionDisposition.RELEASE, kind = LegalKind.ESTATE)
        assertThat(RevisionGuard.evaluate(hold(), foreign)).isEqualTo(RevisionOutcome.CONFLICT)
    }

    @Test
    fun `legal kind is required exactly for legal restrictions`() {
        assertThatIllegalArgumentException().isThrownBy {
            RestrictionIdentity(account, RestrictionSource.LEGAL, pocket)
        }
        assertThatIllegalArgumentException().isThrownBy {
            RestrictionIdentity(account, RestrictionSource.FRAUD, pocket, LegalKind.ENFORCEMENT)
        }
    }

    @Test
    fun `criminal seizure cannot lower its tipping-off class`() {
        assertThat(hold(kind = LegalKind.CRIMINAL_SEIZURE).tippingOff).isEqualTo(TippingOffClass.RESTRICTED)
        assertThatIllegalArgumentException().isThrownBy {
            hold(kind = LegalKind.CRIMINAL_SEIZURE).copy(tippingOff = TippingOffClass.NONE)
        }
    }

    @Test
    fun `reason and representation are optional and outside the identity`() {
        val withReason = hold().copy(
            reasonCode = RestrictionReasonCode("GARNISHMENT"),
            representationRef = UUID.randomUUID(),
        )
        assertThat(withReason.identity).isEqualTo(hold().identity)
        assertThat(hold().reasonCode).isNull()
        assertThatIllegalArgumentException().isThrownBy { RestrictionReasonCode("lower") }
    }

    // --- validation ------------------------------------------------------------------------------

    @Test
    fun `invalid snapshots are rejected`() {
        assertThatIllegalArgumentException().isThrownBy { hold(revision = 0) }
        assertThatIllegalArgumentException().isThrownBy { hold(digest = "A".repeat(64)) }
        assertThatIllegalArgumentException().isThrownBy { hold(amount = null) }
        assertThatIllegalArgumentException().isThrownBy {
            hold(disposition = RestrictionDisposition.PENDING)
        }
        assertThatIllegalArgumentException().isThrownBy {
            hold(amount = RestrictionAmount.Limited(BigDecimal.ONE, CurrencyCode.EUR))
        }
        assertThatIllegalArgumentException().isThrownBy {
            hold(scope = RestrictionScope.Account(account))
        }
        assertThatIllegalArgumentException().isThrownBy { RestrictionAmount.Limited(BigDecimal.ZERO, czk) }
        assertThatIllegalArgumentException().isThrownBy { RestrictionReasonCode("lower") }
        assertThat(hold(scope = RestrictionScope.Account(account), amount = RestrictionAmount.Full).restrictionId)
            .isNotNull()
    }

    @Test
    fun `an AML restriction cannot lower its tipping-off class`() {
        val aml = hold(source = RestrictionSource.AML)
        assertThat(aml.tippingOff).isEqualTo(TippingOffClass.RESTRICTED)
        assertThatIllegalArgumentException().isThrownBy { aml.copy(tippingOff = TippingOffClass.NONE) }
    }

    // --- ledger policy: which restrictions, never how much --------------------------------------

    private fun rule(vararg r: Restriction) = LedgerRestrictionPolicy.rule(account, czk, r.toList())

    private val full = RestrictionAmount.Full

    @Test
    fun `nothing applicable is free`() {
        assertThat(rule()).isEqualTo(LedgerDebitRule.FREE)
        assertThat(rule(release())).isEqualTo(LedgerDebitRule.FREE)
        assertThat(rule(hold(scope = RestrictionScope.Pocket(account, CurrencyCode.EUR), amount = full)))
            .isEqualTo(LedgerDebitRule.FREE)
        assertThat(rule(hold(scope = RestrictionScope.Party(UUID.randomUUID()), amount = full)))
            .isEqualTo(LedgerDebitRule.FREE)
    }

    @Test
    fun `any legal restriction makes the posting permit the fence, whatever its extent`() {
        assertThat(rule(hold())).isEqualTo(LedgerDebitRule.PERMIT_REQUIRED)
        assertThat(rule(hold(amount = full))).isEqualTo(LedgerDebitRule.PERMIT_REQUIRED)
        assertThat(rule(hold(amount = null, disposition = RestrictionDisposition.PENDING)))
            .isEqualTo(LedgerDebitRule.PERMIT_REQUIRED)
        assertThat(rule(hold(scope = RestrictionScope.Account(account), amount = full)))
            .isEqualTo(LedgerDebitRule.PERMIT_REQUIRED)
    }

    @Test
    fun `non-legal amount holds belong to Balance and are free here`() {
        assertThat(rule(hold(source = RestrictionSource.FRAUD))).isEqualTo(LedgerDebitRule.FREE)
    }

    @Test
    fun `non-legal full or pending refuses, and beats a legal permit`() {
        val frozen = hold(source = RestrictionSource.OPERATOR, amount = full, id = UUID.randomUUID())
        val pending = hold(
            source = RestrictionSource.AML,
            amount = null,
            disposition = RestrictionDisposition.PENDING,
            id = UUID.randomUUID(),
        )
        assertThat(rule(frozen)).isEqualTo(LedgerDebitRule.REFUSED)
        assertThat(rule(pending)).isEqualTo(LedgerDebitRule.REFUSED)
        assertThat(rule(hold(), frozen)).isEqualTo(LedgerDebitRule.REFUSED)
        val accountWide =
            hold(source = RestrictionSource.PARTY_STANDING, scope = RestrictionScope.Account(account), amount = full)
        assertThat(rule(accountWide)).isEqualTo(LedgerDebitRule.REFUSED)
    }

    private fun <T> permutations(values: List<T>): List<List<T>> = if (values.isEmpty()) {
        listOf(emptyList())
    } else {
        values.indices.flatMap { i ->
            permutations(values.filterIndexed { j, _ -> j != i }).map { listOf(values[i]) + it }
        }
    }
}
