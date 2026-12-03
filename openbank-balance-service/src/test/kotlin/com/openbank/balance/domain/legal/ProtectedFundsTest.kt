// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.domain.legal

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class ProtectedFundsTest {
    private val schedule = UnseizableAmountSchedule(
        multiple = listOf(EffectivePeriod(LocalDate.parse("2025-10-01"), null, BigDecimal(3), verified = true)),
        subsistenceMinimum = listOf(
            EffectivePeriod(
                LocalDate.parse("2025-10-01"),
                LocalDate.parse("2026-09-30"),
                BigDecimal(4860),
                verified = true,
            ),
            EffectivePeriod(LocalDate.parse("2026-10-01"), null, BigDecimal(9999), verified = false),
        ),
        currency = "CZK",
    )

    @Test
    fun `s304b one-off amount is three subsistence minima at the delivery day`() {
        assertThat(schedule.amountOn(LocalDate.parse("2025-10-01"))).isEqualTo(
            ProtectedAmount(BigDecimal("14580.00"), false, LocalDate.parse("2025-10-01")),
        )
        assertThat(schedule.amountOn(LocalDate.parse("2026-09-30")).provisional).isFalse()
    }

    @Test
    fun `a date no verified period covers keeps the nearest verified protection, flagged provisional`() {
        // Never the unverified 9 999, never a refusal: the debtor stays protected at 14 580.
        val after = schedule.amountOn(LocalDate.parse("2026-12-03"))
        assertThat(after.value).isEqualByComparingTo("14580")
        assertThat(after.provisional).isTrue()
        val before = schedule.amountOn(LocalDate.parse("2025-09-30"))
        assertThat(before.value).isEqualByComparingTo("14580")
        assertThat(before.provisional).isTrue()
        assertThatThrownBy {
            UnseizableAmountSchedule(emptyList(), emptyList(), "CZK").amountOn(LocalDate.parse("2026-01-01"))
        }.isInstanceOf(UnverifiedLegalParameterException::class.java)
    }

    @Test
    fun `overlapping parameter periods are rejected`() {
        assertThatThrownBy {
            UnseizableAmountSchedule(
                listOf(
                    EffectivePeriod(LocalDate.parse("2025-01-01"), null, BigDecimal(3), true),
                    EffectivePeriod(LocalDate.parse("2026-01-01"), null, BigDecimal(4), true),
                ),
                emptyList(),
                "CZK",
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `s309 earlier delivery day is satisfied first, same day shares pro rata rounded down`() {
        val early = UUID.randomUUID()
        val sameA = UUID.randomUUID()
        val sameB = UUID.randomUUID()
        val d1 = LocalDate.parse("2026-03-01")
        val d2 = LocalDate.parse("2026-03-02")
        val shares = SeizurePriority.allocate(
            BigDecimal("1000.00"),
            listOf(
                RankedClaim(sameA, d2, BigDecimal("1000")),
                RankedClaim(early, d1, BigDecimal("400")),
                RankedClaim(sameB, d2, BigDecimal("2000")),
            ),
        )
        assertThat(shares[early]).isEqualByComparingTo("400")
        assertThat(shares[sameA]).isEqualByComparingTo("200.00")
        assertThat(shares[sameB]).isEqualByComparingTo("400.00")
        val odd = SeizurePriority.allocate(
            BigDecimal("100.00"),
            listOf(RankedClaim(sameA, d1, BigDecimal("100")), RankedClaim(sameB, d1, BigDecimal("200"))),
        )
        assertThat(odd.values.fold(BigDecimal.ZERO, BigDecimal::add)).isLessThanOrEqualTo(BigDecimal("100.00"))
        assertThat(odd[sameA]).isEqualByComparingTo("33.33")
        assertThat(odd[sameB]).isEqualByComparingTo("66.66")
    }

    @Test
    fun `s309 a same-day creditor asking repeatedly never exceeds its pro rata half`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val day = LocalDate.parse("2026-03-01")
        var seizable = BigDecimal("100")
        var received = BigDecimal.ZERO
        repeat(20) {
            val share = SeizurePriority.entitlements(
                seizable,
                listOf(
                    PocketClaim(first, day, BigDecimal("100"), received),
                    PocketClaim(second, day, BigDecimal("100"), BigDecimal.ZERO),
                ),
            )[first]!!
            val take = share.min(BigDecimal("5"))
            seizable -= take
            received += take
        }
        assertThat(received).isEqualByComparingTo("50")
        assertThat(
            SeizurePriority.entitlements(
                seizable,
                listOf(
                    PocketClaim(first, day, BigDecimal("100"), received),
                    PocketClaim(second, day, BigDecimal("100"), BigDecimal.ZERO),
                ),
            )[second],
        ).isEqualByComparingTo("50")
    }

    @Test
    fun `an entitlement is never paid beyond what is seizable now`() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val senior = UUID.randomUUID()
        val day = LocalDate.parse("2026-03-01")
        // A took the whole 100 before B (same day) was entered: nothing is left to give B.
        assertThat(
            SeizurePriority.entitlements(
                BigDecimal.ZERO,
                listOf(
                    PocketClaim(a, day, BigDecimal("100"), BigDecimal("100")),
                    PocketClaim(b, day, BigDecimal("100"), BigDecimal.ZERO),
                ),
            )[b],
        ).isEqualByComparingTo("0")
        // A senior order entered after a junior was paid gets only what is still on the pocket.
        val shares = SeizurePriority.entitlements(
            BigDecimal("30"),
            listOf(
                PocketClaim(senior, day.minusDays(1), BigDecimal("100"), BigDecimal.ZERO),
                PocketClaim(a, day, BigDecimal("100"), BigDecimal("70")),
            ),
        )
        assertThat(shares[senior]).isEqualByComparingTo("30")
        assertThat(shares[a]).isEqualByComparingTo("0")
    }

    @Test
    fun `a pack value with an impossible scale fails at load, not per request`() {
        assertThatThrownBy {
            UnseizableAmountSchedule(
                listOf(EffectivePeriod(LocalDate.parse("2025-10-01"), null, BigDecimal("3.5"), true)),
                listOf(EffectivePeriod(LocalDate.parse("2025-10-01"), null, BigDecimal("4860"), true)),
                "CZK",
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            UnseizableAmountSchedule(
                listOf(EffectivePeriod(LocalDate.parse("2025-10-01"), null, BigDecimal("3"), true)),
                listOf(EffectivePeriod(LocalDate.parse("2025-10-01"), null, BigDecimal("4860.001"), true)),
                "CZK",
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `nothing is allocated from a negative or empty seizable amount`() {
        val p = UUID.randomUUID()
        assertThat(
            SeizurePriority.allocate(BigDecimal("-5"), listOf(RankedClaim(p, LocalDate.now(), BigDecimal.TEN)))[p],
        )
            .isEqualByComparingTo("0")
    }

    @Test
    fun `s307 remittance is due the day after the notice of legal force, or after maturity`() {
        val notice = LocalDate.parse("2026-03-10")
        assertThat(RemittanceDate.earliest(null, null)).isNull()
        assertThat(RemittanceDate.earliest(notice, null)).isEqualTo(LocalDate.parse("2026-03-11"))
        assertThat(
            RemittanceDate.earliest(notice, LocalDate.parse("2026-01-01")),
        ).isEqualTo(LocalDate.parse("2026-03-11"))
        assertThat(
            RemittanceDate.earliest(notice, LocalDate.parse("2026-04-30")),
        ).isEqualTo(LocalDate.parse("2026-05-01"))
    }

    @Test
    fun `s304b protected amount is paid only from the highest-balance account`() {
        val low = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val high = UUID.fromString("00000000-0000-0000-0000-000000000002")
        assertThat(
            ProtectedAccountSelection.select(mapOf(low to BigDecimal("10"), high to BigDecimal("20"))),
        ).isEqualTo(high)
        assertThat(
            ProtectedAccountSelection.select(mapOf(high to BigDecimal("10"), low to BigDecimal("10"))),
        ).isEqualTo(low)
    }

    @Test
    fun `seizable funds never include the protected remainder`() {
        assertThat(
            SeizableFunds.of(BigDecimal("20000"), BigDecimal("100"), BigDecimal("14580")),
        ).isEqualByComparingTo("5320")
        assertThat(
            SeizableFunds.of(BigDecimal("10000"), BigDecimal.ZERO, BigDecimal("14580")),
        ).isEqualByComparingTo("0")
    }

    @Test
    fun `debtor takes the unattached excess first, then the allowance, never the attached part`() {
        // 30 000 on the account, 10 000 claimed, 14 580 protected: 5 420 is free excess.
        val within = DebtorWithdrawal.plan(
            BigDecimal("6000"),
            BigDecimal("30000"),
            BigDecimal.ZERO,
            BigDecimal("10000"),
            BigDecimal("14580"),
        )
        assertThat(within).isEqualTo(DebtorWithdrawal(BigDecimal("5420"), BigDecimal("580")))
        // 20 000 on the account: no excess, the whole 14 580 is payable, one crown more is not.
        assertThat(
            DebtorWithdrawal.plan(
                BigDecimal("14580"),
                BigDecimal("20000"),
                BigDecimal.ZERO,
                BigDecimal("10000"),
                BigDecimal("14580"),
            ),
        )
            .isEqualTo(DebtorWithdrawal(BigDecimal.ZERO, BigDecimal("14580")))
        assertThat(
            DebtorWithdrawal.plan(
                BigDecimal("14581"),
                BigDecimal("20000"),
                BigDecimal.ZERO,
                BigDecimal("10000"),
                BigDecimal("14580"),
            ),
        )
            .isNull()
        // A pending authorisation reduces what is left to protect.
        assertThat(
            DebtorWithdrawal.plan(
                BigDecimal("14580"),
                BigDecimal("14580"),
                BigDecimal("1"),
                BigDecimal("10000"),
                BigDecimal("14580"),
            ),
        )
            .isNull()
        assertThat(
            DebtorWithdrawal.plan(BigDecimal.ZERO, BigDecimal("1"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE),
        ).isNull()
    }

    @Test
    fun `an allowance cannot be overdrawn`() {
        val a =
            ProtectedAllowance(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "CZK",
                BigDecimal("14580"),
                null,
                BigDecimal("14000"),
            )
        assertThat(a.canDraw(BigDecimal("580"))).isTrue()
        assertThat(a.canDraw(BigDecimal("581"))).isFalse()
        assertThatThrownBy { a.copy(drawn = BigDecimal("14581")) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
