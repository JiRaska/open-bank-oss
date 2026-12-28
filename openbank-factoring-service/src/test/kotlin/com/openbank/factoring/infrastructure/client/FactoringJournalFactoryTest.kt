// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class FactoringJournalFactoryTest {
    private val config = FactoringLedgerConfig(
        receivable = UUID.randomUUID(),
        feeIncome = UUID.randomUUID(),
        depositControl = UUID.randomUUID(),
        reservePayable = UUID.randomUUID(),
        sellerAccount = UUID.randomUUID(),
        debtorAccount = UUID.randomUUID(),
        systemActor = UUID.randomUUID(),
    )
    private val receivable = Receivable.new(
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        "seller",
        "12345678",
        "INV",
        Money.czk("100000"),
        LocalDate.parse("2027-01-31"),
    )
    private val operation = AccountingOperation(
        receivable.id, AccountingKind.FUNDING, receivable.id, receivable.id, Money.czk("80000"), "actor",
        LocalDate.parse("2026-12-15"), UUID.randomUUID().toString(), "factoring:funding:${receivable.id}",
    )

    @Test
    fun `funding balances principal advance fee and reserve with an explicit origin`() {
        val facility = Facility(
            receivable.facilityId,
            receivable.sellerId,
            Money.czk("100000"),
            FundingTerms(
                BigDecimal("0.8"),
                BigDecimal("0.01"),
            ),
        )
        val request = FactoringJournalFactory.funding(operation, receivable, facility, config)
        assertEquals(operation.idempotencyKey, request.idempotencyKey)
        assertEquals("OTHER", request.origin.kind)
        assertEquals(Money.czk("100000").amount, request.lines.filter { it.side == "DEBIT" }.sumOf { it.amount })
        assertEquals(Money.czk("100000").amount, request.lines.filter { it.side == "CREDIT" }.sumOf { it.amount })
        val reserve = request.lines.single { it.glAccountId == config.reservePayable }
        assertEquals("CREDIT", reserve.side)
        assertEquals(Money.czk("19000").amount, reserve.amount)
        assertEquals(null, reserve.subAccountId)
        assertEquals(config.sellerAccount, request.lines.single { it.subAccountId != null }.subAccountId)
        assertEquals(Money.czk("80000").amount, request.lines.single { it.subAccountId != null }.amount)
    }

    @Test
    fun `reserve must be configured separately from any customer deposit or income account`() {
        listOf(config.depositControl, config.receivable, config.feeIncome, UUID(0, 0)).forEach { invalid ->
            org.junit.jupiter.api.assertThrows<IllegalArgumentException> { config.copy(reservePayable = invalid) }
        }
    }

    @Test
    fun `collection replays identical identity and carries debtor debit`() {
        val collection = operation.copy(kind = AccountingKind.COLLECTION, amount = Money.czk("100000"))
        val first = FactoringJournalFactory.collection(collection, receivable, config)
        val second = FactoringJournalFactory.collection(collection, receivable, config)
        assertEquals(first, second)
        assertEquals("DEBIT", first.lines.single { it.subAccountId == config.debtorAccount }.side)
        assertEquals(
            first.lines.sumOf {
                if (it.side ==
                    "DEBIT"
                ) {
                    it.amount
                } else {
                    -it.amount
                }
            },
            BigDecimal.ZERO.setScale(2),
        )
    }
}
