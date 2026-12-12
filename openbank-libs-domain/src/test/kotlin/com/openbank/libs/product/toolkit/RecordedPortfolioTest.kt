// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.PostingDirection
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

/** The recorded-history reader behind the catalog repricing backtest (ADR-0352 §11.4). Negative cases first. */
class RecordedPortfolioTest {

    private val from = LocalDate.parse("2026-01-01")
    private val to = LocalDate.parse("2026-01-31")
    private val limits = RecordedPortfolio.Limits(
        maxAccounts = 2,
        maxRangeDays = 31,
        maxAccountDays = 62,
        maxPostingsPerAccount = 2,
    )

    private fun fixture(steps: String, id: String = "\"a1\"", zone: String = "UTC") = """
        {"zone":"$zone","accounts":[{"id":$id,
          "state":{"currency":"EUR","balance":"500.00","openedOn":"2025-12-01"},
          "steps":[$steps]}]}
    """.trimIndent()

    private val deposit =
        """{"at":"2026-01-10T12:00:00Z","hook":"prePosting","posting":{"kind":"DEPOSIT","direction":"CREDIT","amount":"100.00"}}"""

    private fun parse(json: String, end: LocalDate = to) = RecordedPortfolio.parse(json, from, end, limits)

    @Test
    fun `a non-posting step is refused, never silently dropped`() {
        val scheduled = """{"at":"2026-01-05T00:00:00Z","hook":"scheduled","tag":"ACCRUAL"}"""
        assertThatThrownBy { parse(fixture(scheduled)) }
            .isInstanceOf(ProductInputException::class.java)
            .hasMessageContaining("only prePosting steps")
    }

    @Test
    fun `a posting without an amount, or with a zero or negative one, is refused, never read as zero`() {
        val missing = deposit.replace(""","amount":"100.00"""", "")
        assertThat(missing).doesNotContain("amount")
        assertThatThrownBy { parse(fixture(missing)) }.hasMessageContaining("must carry exactly")
        for (bad in listOf("\"-100.00\"", "\"0.00\"", "-5", "\"abc\"", "null")) {
            assertThatThrownBy { parse(fixture(deposit.replace("\"100.00\"", bad))) }
                .describedAs(bad)
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining("amount must be a positive decimal")
        }
    }

    @Test
    fun `a step or posting member beyond the strict grammar is refused, never dropped`() {
        for (extra in listOf(""""tag":"X",""", """"parameter":"interest.rate",""", """"newValue":"0.05",""")) {
            assertThatThrownBy { parse(fixture(deposit.replace("{\"at\"", "{$extra\"at\""))) }
                .describedAs(extra)
                .hasMessageContaining("must carry exactly")
        }
        assertThatThrownBy { parse(fixture(deposit.replace("\"kind\"", "\"memo\":\"x\",\"kind\""))) }
            .hasMessageContaining("posting must carry exactly")
    }

    @Test
    fun `a movement the product posts itself is refused, so the replay never counts it twice`() {
        assertThat(RecordedPortfolio.CUSTOMER_KINDS)
            .containsExactlyInAnyOrder("DEPOSIT", "WITHDRAWAL", "CARD_PAYMENT", "TRANSFER_OUT", "TRANSFER_IN")
        for (kind in listOf("INTEREST", "FEE", "PENALTY")) {
            assertThatThrownBy { parse(fixture(deposit.replace("DEPOSIT", kind))) }
                .describedAs(kind)
                .hasMessageContaining("must be a customer movement")
        }
        val withdrawal = deposit.replace("DEPOSIT", "WITHDRAWAL").replace("CREDIT", "DEBIT")
        assertThat(parse(fixture(withdrawal)).portfolio.accounts.single().postings).hasSize(1)
    }

    @Test
    fun `a posting outside the range is refused`() {
        assertThatThrownBy { parse(fixture(deposit), LocalDate.parse("2026-01-05")) }
            .isInstanceOf(ProductInputException::class.java)
            .hasMessageContaining("outside")
    }

    @Test
    fun `every budget is enforced before any replay`() {
        assertThatThrownBy { parse(fixture(""), LocalDate.parse("2026-02-01")) }
            .hasMessageContaining("exceeds 31")
        assertThatThrownBy { parse(fixture("$deposit,$deposit,$deposit")) }
            .hasMessageContaining("steps exceeds 2")
        assertThatThrownBy { parse("""{"zone":"UTC","accounts":[]}""") }
            .hasMessageContaining("1..2 accounts")
        val tight = limits.copy(maxAccountDays = 30)
        assertThatThrownBy { RecordedPortfolio.parse(fixture(""), from, to, tight) }
            .hasMessageContaining("account-days")
    }

    @Test
    fun `a non-string id, a malformed document and unordered postings are input errors`() {
        assertThatThrownBy { parse(fixture(deposit, id = "7")) }.hasMessageContaining("id must be a string")
        assertThatThrownBy { parse("{") }.isInstanceOf(ProductInputException::class.java)
        val early = deposit.replace("2026-01-10", "2026-01-03")
        assertThatThrownBy { parse(fixture("$deposit,$early")) }
            .isInstanceOf(ProductInputException::class.java)
            .hasMessageContaining("date order")
    }

    @Test
    fun `a recorded history becomes a replay portfolio dated in the fixture zone`() {
        val late = deposit.replace("2026-01-10T12:00:00Z", "2026-01-10T23:30:00Z")
        val parsed = parse(fixture(late, zone = "Europe/Prague"))
        assertThat(parsed.range.zone.id).isEqualTo("Europe/Prague")
        assertThat(parsed.portfolio.seed).isNull()
        val account = parsed.portfolio.accounts.single()
        assertThat(account.id).isEqualTo("a1")
        val posting = account.postings.single()
        // 23:30Z is already the next day in Prague: the zone decides the replay day.
        assertThat(posting.on).isEqualTo(LocalDate.parse("2026-01-11"))
        assertThat(posting.posting.kind).isEqualTo(EventKind.DEPOSIT)
        assertThat(posting.posting.direction).isEqualTo(PostingDirection.CREDIT)
        assertThat(posting.posting.amount).isEqualByComparingTo(BigDecimal("100.00"))
    }
}
