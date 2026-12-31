// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.domain

import com.openbank.treasury.domain.DealFixtures.FRIDAY
import com.openbank.treasury.domain.DealFixtures.MONDAY
import com.openbank.treasury.domain.DealFixtures.NOW
import com.openbank.treasury.domain.DealFixtures.agent
import com.openbank.treasury.domain.DealFixtures.approver
import com.openbank.treasury.domain.DealFixtures.bankA
import com.openbank.treasury.domain.DealFixtures.dealer
import com.openbank.treasury.domain.DealFixtures.placement
import com.openbank.treasury.domain.DealFixtures.serviceAccount
import com.openbank.treasury.domain.DealFixtures.withinLimit
import com.openbank.treasury.domain.model.Actor
import com.openbank.treasury.domain.model.ActorNotPermittedException
import com.openbank.treasury.domain.model.ActorType
import com.openbank.treasury.domain.model.DayCountConvention
import com.openbank.treasury.domain.model.Deal
import com.openbank.treasury.domain.model.DealCalendars
import com.openbank.treasury.domain.model.DealState
import com.openbank.treasury.domain.model.FourEyesViolationException
import com.openbank.treasury.domain.model.LimitBreachedException
import com.openbank.treasury.domain.model.LimitCheck
import com.openbank.treasury.domain.model.ProductType
import com.openbank.treasury.domain.model.SimpleInterest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class DealTest {

    private fun booked(): Deal {
        val d = placement()
        return d.submit(
            dealer,
            withinLimit(d),
            NOW,
            DealFixtures.withinProduct,
        ).approve(approver, withinLimit(d), NOW, DealFixtures.withinProduct)
    }

    /** ADR-0315 D2: the back office records the counterparty's confirmation. */
    private fun confirmed(): Deal = booked().confirm(approver, NOW, "CPTY-REF-1")

    @Nested
    inner class Lifecycle {
        @Test
        fun `the happy path walks DRAFT to MATURED and records every step`() {
            val matured = confirmed()
                .settle(approver, MONDAY, NOW)
                .mature(Actor.SIMULATED_MARKET, LocalDate.parse("2026-10-21"), NOW)
            assertThat(matured.state).isEqualTo(DealState.MATURED)
            assertThat(matured.history.map { it.to }).containsExactly(
                DealState.DRAFT,
                DealState.PENDING_APPROVAL,
                DealState.BOOKED,
                DealState.CONFIRMED,
                DealState.SETTLED,
                DealState.MATURED,
            )
            assertThat(matured.approvedBy).isEqualTo(approver)
        }

        @Test
        fun `a rejection returns the deal to DRAFT with the reason on its timeline`() {
            val d = placement()
            val rejected = d.submit(
                dealer,
                withinLimit(d),
                NOW,
                DealFixtures.withinProduct,
            ).reject(approver, "rate off-market", NOW)
            assertThat(rejected.state).isEqualTo(DealState.DRAFT)
            assertThat(rejected.history.last().note).contains("rate off-market")
            assertThat(rejected.submittedBy).isNull()
        }

        @Test
        fun `cancel is allowed before booking only`() {
            assertThat(placement().cancel(dealer, NOW).state).isEqualTo(DealState.CANCELLED)
            assertThatThrownBy { booked().cancel(dealer, NOW) }.isInstanceOf(IllegalStateException::class.java)
        }

        @Test
        fun `a deal cannot settle before its value date nor mature before maturity`() {
            val d = placement()
            val future = Deal.draft(
                d.id, d.product, d.counterpartyId, d.currency, d.principal, d.rate,
                MONDAY, FRIDAY, null, dealer, NOW,
            )
            val b = future.submit(
                dealer,
                withinLimit(future),
                NOW,
                DealFixtures.withinProduct,
            ).approve(approver, withinLimit(future), NOW, DealFixtures.withinProduct)
                .confirm(approver, NOW)
            assertThatThrownBy { b.settle(approver, MONDAY, NOW) }.isInstanceOf(IllegalStateException::class.java)
            val settled = confirmed().settle(approver, MONDAY, NOW)
            assertThatThrownBy { settled.mature(approver, MONDAY, NOW) }.isInstanceOf(IllegalStateException::class.java)
        }

        @Test
        fun `a booked, confirmed or settled deal can be reversed, a matured one cannot`() {
            assertThat(booked().reverse(approver, "wrong counterparty", NOW).state).isEqualTo(DealState.REVERSED)
            assertThat(confirmed().reverse(approver, "counterparty disputes", NOW).state).isEqualTo(DealState.REVERSED)
            assertThat(confirmed().settle(approver, MONDAY, NOW).reverse(approver, "fat finger", NOW).state)
                .isEqualTo(DealState.REVERSED)
            val matured = confirmed().settle(approver, MONDAY, NOW).mature(approver, LocalDate.parse("2026-10-21"), NOW)
            assertThatThrownBy {
                matured.reverse(approver, "too late", NOW)
            }.isInstanceOf(IllegalStateException::class.java)
        }

        @Test
        fun `approving a DRAFT that was never submitted is refused`() {
            val d = placement()
            assertThatThrownBy {
                d.approve(approver, withinLimit(d), NOW, DealFixtures.withinProduct)
            }.isInstanceOf(IllegalStateException::class.java)
        }
    }

    /** ADR-0315 D2: BOOKED -> CONFIRMED -> SETTLED, and every way to get it wrong. */
    @Nested
    inner class Confirmation {
        @Test
        fun `a back-office person confirms a BOOKED deal, posting nothing, with the reference on the timeline`() {
            val c = confirmed()
            assertThat(c.state).isEqualTo(DealState.CONFIRMED)
            assertThat(c.history.last().from).isEqualTo(DealState.BOOKED)
            assertThat(c.history.last().actor).isEqualTo(approver)
            assertThat(c.history.last().note).isEqualTo("counterparty confirmation received: CPTY-REF-1")
            assertThat(c.consumesLimit).describedAs("still unsettled placement: still on the limit").isTrue()
        }

        @Test
        fun `the simulated counterparty confirms as SYSTEM`() {
            assertThat(booked().confirm(Actor.SIMULATED_MARKET, NOW).state).isEqualTo(DealState.CONFIRMED)
        }

        @Test
        fun `only a BOOKED deal can be confirmed`() {
            val d = placement()
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            listOf(d, pending, confirmed(), confirmed().settle(approver, MONDAY, NOW), d.cancel(dealer, NOW)).forEach {
                assertThatThrownBy { it.confirm(approver, NOW) }
                    .describedAs("confirm from ${it.state}")
                    .isInstanceOf(IllegalStateException::class.java)
            }
        }

        @Test
        fun `the dealer who created or submitted the deal may not confirm it`() {
            assertThatThrownBy { booked().confirm(dealer, NOW) }
                .isInstanceOf(FourEyesViolationException::class.java)
                .hasMessageContaining("creator")
            val d = placement()
            val submittedByOther = d.submit(
                Actor("sara.dealer", ActorType.HUMAN),
                withinLimit(d),
                NOW,
                DealFixtures.withinProduct,
            )
                .approve(approver, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { submittedByOther.confirm(Actor("sara.dealer", ActorType.HUMAN), NOW) }
                .isInstanceOf(FourEyesViolationException::class.java)
                .hasMessageContaining("submitter")
        }

        @Test
        fun `an AI agent or a service account can never confirm`() {
            assertThatThrownBy { booked().confirm(agent, NOW) }.isInstanceOf(ActorNotPermittedException::class.java)
            assertThatThrownBy { booked().confirm(serviceAccount, NOW) }
                .isInstanceOf(ActorNotPermittedException::class.java)
        }

        @Test
        fun `settlement requires CONFIRMED by default - a BOOKED deal is refused and says why`() {
            assertThatThrownBy { booked().settle(approver, MONDAY, NOW) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("confirmation is required")
            assertThatThrownBy { booked().settle(Actor.SIMULATED_MARKET, MONDAY, NOW, confirmationRequired = true) }
                .isInstanceOf(IllegalStateException::class.java)
        }

        @Test
        fun `with confirmation not required a legacy BOOKED deal still settles, and a CONFIRMED one too`() {
            val settled = booked().settle(approver, MONDAY, NOW, confirmationRequired = false)
            assertThat(settled.state).isEqualTo(DealState.SETTLED)
            assertThat(settled.history.map { it.to }).doesNotContain(DealState.CONFIRMED)
            assertThat(confirmed().settle(approver, MONDAY, NOW, confirmationRequired = false).state)
                .isEqualTo(DealState.SETTLED)
        }

        @Test
        fun `the relaxed flag opens BOOKED only - nothing earlier settles either way`() {
            val d = placement()
            listOf(d, d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)).forEach { early ->
                listOf(true, false).forEach { required ->
                    assertThatThrownBy { early.settle(approver, MONDAY, NOW, required) }
                        .isInstanceOf(IllegalStateException::class.java)
                }
            }
            assertThat(Deal.settleableStates(true)).containsExactly(DealState.CONFIRMED)
            assertThat(Deal.settleableStates(false)).containsExactlyInAnyOrder(DealState.BOOKED, DealState.CONFIRMED)
        }

        @Test
        fun `a confirmed placement is on the limit - the single on-book set includes CONFIRMED`() {
            assertThat(Deal.LIMIT_CONSUMING_STATES).contains(DealState.CONFIRMED)
            assertThat(Deal.FX_LIMIT_CONSUMING_STATES).contains(DealState.CONFIRMED)
        }

        @Test
        fun `a confirmation reference longer than 200 characters is refused`() {
            assertThatThrownBy { booked().confirm(approver, NOW, "x".repeat(201)) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Nested
    inner class FourEyes {
        @Test
        fun `returning a submission to draft also requires an independent human`() {
            val d = placement(by = dealer)
            val colleague = Actor("carl.colleague", ActorType.HUMAN)
            val pending = d.submit(colleague, withinLimit(d), NOW, DealFixtures.withinProduct)
            listOf(dealer, colleague).forEach { maker ->
                assertThatThrownBy { pending.reject(maker, "incorrect terms", NOW) }
                    .isInstanceOf(FourEyesViolationException::class.java)
            }
            assertThat(pending.reject(approver, "incorrect terms", NOW).state).isEqualTo(DealState.DRAFT)
        }

        @Test
        fun `the creator cannot approve their own deal`() {
            val d = placement(by = dealer)
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { pending.approve(dealer, withinLimit(d), NOW, DealFixtures.withinProduct) }
                .isInstanceOf(FourEyesViolationException::class.java)
                .hasMessageContaining("creator")
        }

        @Test
        fun `the submitter cannot approve either`() {
            val d = placement(by = dealer)
            val colleague = Actor("carl.colleague", ActorType.HUMAN)
            val pending = d.submit(colleague, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { pending.approve(colleague, withinLimit(d), NOW, DealFixtures.withinProduct) }
                .isInstanceOf(FourEyesViolationException::class.java)
                .hasMessageContaining("submitter")
        }

        @Test
        fun `the creator cannot reverse their own deal`() {
            assertThatThrownBy {
                booked().reverse(dealer, "oops", NOW)
            }.isInstanceOf(FourEyesViolationException::class.java)
        }
    }

    @Nested
    inner class NonHumanPrincipals {
        @Test
        fun `an AI agent may draft, with a rationale`() {
            val d = placement(by = agent)
            assertThat(d.state).isEqualTo(DealState.DRAFT)
            assertThat(d.rationale).isNotBlank()
        }

        @Test
        fun `an AI agent draft without a rationale is refused`() {
            assertThatThrownBy {
                Deal.draft(
                    placement().id, ProductType.MM_PLACEMENT, "SIMBK-A", "CZK", BigDecimal.TEN, BigDecimal.ONE,
                    MONDAY, MONDAY, null, agent, NOW, rationale = null, inputs = """{"quote":"4.10"}""",
                )
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("rationale")
        }

        @Test
        fun `an AI agent draft without its inputs is refused`() {
            assertThatThrownBy {
                Deal.draft(
                    placement().id, ProductType.MM_PLACEMENT, "SIMBK-A", "CZK", BigDecimal.TEN, BigDecimal.ONE,
                    MONDAY, MONDAY, null, agent, NOW, rationale = "curve says so", inputs = null,
                )
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("inputs")
        }

        @Test
        fun `an AI agent draft keeps its inputs and consumes no limit`() {
            val d = placement(by = agent)
            assertThat(d.inputs).isEqualTo("""{"quote":"4.10"}""")
            assertThat(d.consumesLimit).isFalse()
        }

        @Test
        fun `an AI agent can never approve, even a deal a human created and submitted`() {
            val d = placement(by = dealer)
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { pending.approve(agent, withinLimit(d), NOW, DealFixtures.withinProduct) }
                .isInstanceOf(ActorNotPermittedException::class.java)
        }

        @Test
        fun `an AI agent can never submit, settle, mature or reverse`() {
            val d = placement(by = agent)
            assertThatThrownBy {
                d.submit(agent, withinLimit(d), NOW, DealFixtures.withinProduct)
            }.isInstanceOf(ActorNotPermittedException::class.java)
            val b = confirmed()
            assertThatThrownBy { b.settle(agent, MONDAY, NOW) }.isInstanceOf(ActorNotPermittedException::class.java)
            assertThatThrownBy { b.reverse(agent, "x", NOW) }.isInstanceOf(ActorNotPermittedException::class.java)
            val s = b.settle(approver, MONDAY, NOW)
            assertThatThrownBy { s.mature(agent, LocalDate.parse("2026-10-21"), NOW) }
                .isInstanceOf(ActorNotPermittedException::class.java)
        }

        @Test
        fun `a service account can neither draft nor approve`() {
            assertThatThrownBy { placement(by = serviceAccount) }.isInstanceOf(ActorNotPermittedException::class.java)
            val d = placement()
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { pending.approve(serviceAccount, withinLimit(d), NOW, DealFixtures.withinProduct) }
                .isInstanceOf(ActorNotPermittedException::class.java)
        }

        @Test
        fun `principal names are classified like the authz interceptor does`() {
            assertThat(Actor.fromPrincipalName("agent:x").type).isEqualTo(ActorType.AI_AGENT)
            assertThat(Actor.fromPrincipalName("service-account-openbank-treasury").type).isEqualTo(ActorType.SERVICE)
            assertThat(Actor.fromPrincipalName("jane").type).isEqualTo(ActorType.HUMAN)
        }
    }

    @Nested
    inner class Limits {
        @Test
        fun `a breach at approval blocks booking`() {
            val d = placement(principal = "600000.00")
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            val breach = LimitCheck.of(bankA, d, BigDecimal("500000.00"))
            assertThat(breach.breached).isTrue()
            assertThatThrownBy {
                pending.approve(approver, breach, NOW, DealFixtures.withinProduct)
            }.isInstanceOf(LimitBreachedException::class.java)
        }

        // --- ADR-0315 D4: senior override ---

        private val senior = com.openbank.treasury.domain.model.Actor(
            "sara.senior",
            com.openbank.treasury.domain.model.ActorType.HUMAN,
        )

        private fun breachedPending(): Pair<com.openbank.treasury.domain.model.Deal, LimitCheck> {
            val d = placement(principal = "600000.00")
            val pending = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            return pending to LimitCheck.of(bankA, d, BigDecimal("500000.00"))
        }

        @Test
        fun `a senior override lets a different approver book the breached deal`() {
            val (pending, breach) = breachedPending()
            val overridden = pending.overrideLimit(senior, "ALCO-approved temporary excess", breach, NOW)
            assertThat(overridden.limitOverride!!.by).isEqualTo(senior)
            assertThat(overridden.limitOverride!!.coversExposureUpTo).isEqualByComparingTo("1100000.00")
            assertThat(overridden.history.last().note).contains("limit override").contains("ALCO-approved")
            val booked = overridden.approve(approver, breach, NOW, DealFixtures.withinProduct)
            assertThat(booked.state).isEqualTo(com.openbank.treasury.domain.model.DealState.BOOKED)
        }

        @Test
        fun `an active override counts on its counterparty's limit-currency line only, until booked`() {
            val (pending, breach) = breachedPending()
            val overridden = pending.overrideLimit(senior, "reason", breach, NOW)
            val cp = overridden.counterpartyId
            assertThat(pending.holdsActiveLimitOverride(cp, pending.limitCurrency)).isFalse()
            assertThat(overridden.holdsActiveLimitOverride(cp, overridden.limitCurrency)).isTrue()
            assertThat(overridden.holdsActiveLimitOverride("SIMBK-OTHER", overridden.limitCurrency)).isFalse()
            val other = com.openbank.treasury.domain.model.Deal.SUPPORTED_CURRENCIES.first {
                it !=
                    overridden.limitCurrency
            }
            assertThat(overridden.holdsActiveLimitOverride(cp, other)).isFalse()
            val booked = overridden.approve(approver, breach, NOW, DealFixtures.withinProduct)
            assertThat(booked.holdsActiveLimitOverride(cp, booked.limitCurrency)).isFalse()
        }

        @Test
        fun `the senior who overrode cannot also book the deal`() {
            val (pending, breach) = breachedPending()
            val overridden = pending.overrideLimit(senior, "reason", breach, NOW)
            assertThatThrownBy { overridden.approve(senior, breach, NOW, DealFixtures.withinProduct) }
                .isInstanceOf(com.openbank.treasury.domain.model.FourEyesViolationException::class.java)
        }

        @Test
        fun `an override does not cover exposure that grew after it`() {
            val (pending, breach) = breachedPending()
            val overridden = pending.overrideLimit(senior, "reason", breach, NOW)
            val grown = LimitCheck.of(bankA, placement(principal = "600000.00"), BigDecimal("600000.00"))
            assertThatThrownBy {
                overridden.approve(approver, grown, NOW, DealFixtures.withinProduct)
            }.isInstanceOf(LimitBreachedException::class.java)
        }

        @Test
        fun `no override without a breach, without a reason, by the dealer, or by a machine`() {
            val d = placement(principal = "100000.00")
            val within = d.submit(dealer, withinLimit(d), NOW, DealFixtures.withinProduct)
            assertThatThrownBy { within.overrideLimit(senior, "reason", withinLimit(d), NOW) }
                .isInstanceOf(IllegalStateException::class.java)
            val (pending, breach) = breachedPending()
            assertThatThrownBy { pending.overrideLimit(senior, " ", breach, NOW) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { pending.overrideLimit(dealer, "reason", breach, NOW) }
                .isInstanceOf(com.openbank.treasury.domain.model.FourEyesViolationException::class.java)
            assertThatThrownBy { pending.overrideLimit(agent, "reason", breach, NOW) }
                .isInstanceOf(com.openbank.treasury.domain.model.ActorNotPermittedException::class.java)
        }

        @Test
        fun `a rejection drops the override, so a resubmitted deal needs a fresh one`() {
            val (pending, breach) = breachedPending()
            val back = pending.overrideLimit(senior, "reason", breach, NOW).reject(approver, "rework", NOW)
            assertThat(back.limitOverride).isNull()
        }

        @Test
        fun `exactly at the limit is not a breach`() {
            val d = placement(principal = "1000000.00")
            val check = LimitCheck.of(bankA, d, BigDecimal.ZERO)
            assertThat(check.breached).isFalse()
            assertThat(check.headroomAfter).isEqualByComparingTo("0")
        }

        @Test
        fun `a borrowing consumes no limit`() {
            val d = placement(principal = "99000000.00", product = ProductType.MM_BORROWING)
            val check = LimitCheck.of(bankA, d, BigDecimal("1000000.00"))
            assertThat(check.breached).isFalse()
            assertThat(d.consumesLimit).isFalse()
        }

        @Test
        fun `a currency with no limit line breaches on any placement`() {
            val cp = bankA.copy(limits = mapOf("CZK" to BigDecimal.ONE))
            val d = placement(currency = "EUR", principal = "1.00")
            assertThat(LimitCheck.of(cp, d, BigDecimal.ZERO).breached).isTrue()
        }
    }

    @Nested
    inner class InterestAndCalendar {
        @Test
        fun `interest is ACT over 360`() {
            // 100 000 × 4.25 % × 30 / 360 = 354.1666… -> 354.17
            val d = placement(principal = "100000.00", rate = "4.25", maturity = MONDAY.plusDays(30))
            assertThat(d.days).isEqualTo(30)
            assertThat(d.interest).isEqualByComparingTo("354.17")
        }

        @Test
        fun `a year of 365 days earns more than the nominal rate under ACT-360`() {
            val i = SimpleInterest.of(
                BigDecimal("1000000"),
                BigDecimal("3.60"),
                DayCountConvention.ACT_360,
                MONDAY,
                MONDAY.plusDays(365),
            )
            assertThat(i).isEqualByComparingTo("36500.00")
        }

        @Test
        fun `overnight follows the currency's holiday calendar (#11670)`() {
            // Friday 2026-09-25: Monday 28 September is Czech Statehood Day — closed in CERTIS, open in
            // TARGET2. The weekend-only calendar this replaces matured both on the 28th.
            assertThat(DealCalendars.overnight(FRIDAY, "CZK")).isEqualTo(LocalDate.parse("2026-09-29"))
            assertThat(DealCalendars.overnight(FRIDAY, "EUR")).isEqualTo(LocalDate.parse("2026-09-28"))
            assertThat(DealCalendars.overnight(MONDAY, "CZK")).isEqualTo(LocalDate.parse("2026-09-22"))
        }

        @Test
        fun `Christmas rolls a CZK overnight past three holidays and a weekend, a EUR one past two`() {
            // 2026-12-23 Wed; 24/25/26 Dec closed in CERTIS (26 is a Saturday), 25/26 in TARGET2.
            assertThat(
                DealCalendars.overnight(LocalDate.parse("2026-12-23"), "CZK"),
            ).isEqualTo(LocalDate.parse("2026-12-28"))
            assertThat(
                DealCalendars.overnight(LocalDate.parse("2026-12-23"), "EUR"),
            ).isEqualTo(LocalDate.parse("2026-12-24"))
            // A deal valued ON the 24th (a CZK holiday) still matures on the next CZK business day.
            assertThat(
                DealCalendars.overnight(LocalDate.parse("2026-12-24"), "CZK"),
            ).isEqualTo(LocalDate.parse("2026-12-28"))
            // The weekend-only answer, for the record: 2026-12-24 and 2026-12-25 respectively.
        }

        @Test
        fun `the ČNB facility is always overnight, CZK, facing ČNB`() {
            val d = placement(product = ProductType.CNB_DEPOSIT_FACILITY, counterparty = "CNB", maturity = null)
            assertThat(d.maturityDate).isEqualTo(LocalDate.parse("2026-09-22"))
            assertThatThrownBy {
                placement(product = ProductType.CNB_DEPOSIT_FACILITY, counterparty = "CNB", currency = "EUR")
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                placement(product = ProductType.CNB_DEPOSIT_FACILITY, counterparty = "SIMBK-A")
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { placement(counterparty = "CNB") }.isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `ČNB lombard is overnight, CZK, facing ČNB, with a positive rate, and Friday matures Monday`() {
            fun lombard(
                currency: String = "CZK",
                counterparty: String = "CNB",
                rate: String = "5.75",
                valueDate: LocalDate = MONDAY,
            ) = placement(
                product = ProductType.CNB_LOMBARD,
                counterparty = counterparty,
                currency = currency,
                rate = rate,
                maturity = MONDAY.plusDays(30), // ignored: the facility is overnight
                valueDate = valueDate,
            )
            assertThat(lombard().maturityDate).isEqualTo(LocalDate.parse("2026-09-22"))
            val fri = lombard(valueDate = FRIDAY)
            // #11670: Monday 2026-09-28 is a CERTIS holiday, so a Friday lombard now runs to Tuesday —
            // the ONLY change the calendar makes; the ACT/360 arithmetic is the same.
            assertThat(fri.maturityDate).isEqualTo(LocalDate.parse("2026-09-29"))
            assertThat(fri.days).isEqualTo(4)
            // 1 000 000 × 5.75 % × 4 / 360 = 638.888… -> 638.89 (3 days, the old weekend-only answer: 479.17)
            assertThat(lombard(valueDate = FRIDAY).copy(principal = BigDecimal("1000000.00")).interest)
                .isEqualByComparingTo("638.89")
            assertThat(fri.product.isAsset).describedAs("a borrowing: consumes no limit").isFalse()
            assertThat(LimitCheck.of(bankA, fri, BigDecimal.ZERO).dealAmount).isEqualByComparingTo("0")
            assertThatThrownBy { lombard(currency = "EUR") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { lombard(counterparty = "SIMBK-A") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { lombard(rate = "0") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { fri.copy(maturityDate = FRIDAY.plusDays(1)) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `invalid terms are rejected at draft`() {
            assertThatThrownBy { placement(principal = "0") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { placement(principal = "1.001") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { placement(currency = "USD") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { placement(maturity = MONDAY) }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { placement(rate = "-0.1") }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}
