// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.fund

import com.openbank.pension.application.port.out.ContributionOrderOrigin
import com.openbank.pension.application.port.out.Redemption
import com.openbank.pension.domain.contribution.ContributionSource
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The REST adapter's decisions against a fake pension-fund-service (ADR-0334 S8): the split, the
 * per-leg idempotency keys, and every refusal that must never become a guessed number.
 */
class PensionFundOrdersTest {

    private val equity = UUID.fromString("00000000-0000-4000-8000-0000000000e1")
    private val bonds = UUID.fromString("00000000-0000-4000-8000-0000000000b1")
    private val contract = UUID.randomUUID()

    private class FakeRegister(var holdings: List<HoldingDto>, var strategies: List<StrategyDto>) : FundRegister {
        val orders = linkedMapOf<String, OrderRequestDto>()
        var loseNextResponse = false
        val plans = InMemoryFundOrderPlans()

        override suspend fun holdings(contractId: UUID) = ContractValuationDto(contractId, holdings)

        override suspend fun placeOrder(
            contractId: UUID,
            idempotencyKey: String,
            order: OrderRequestDto,
        ): UnitOrderDto {
            val existing = orders.putIfAbsent(idempotencyKey, order)
            check(existing == null || existing == order) { "Idempotency-Key reused for a different order" }
            if (loseNextResponse) {
                loseNextResponse = false
                error("accepted order response lost")
            }
            return UnitOrderDto(UUID.nameUUIDFromBytes(idempotencyKey.toByteArray()), "PENDING")
        }

        override suspend fun strategies() = strategies

        var transactions: List<UnitTransactionDto> = emptyList()

        override suspend fun transactions(contractId: UUID) = transactions
    }

    private val balanced = StrategyDto(
        UUID.randomUUID(),
        "BALANCED",
        "ACTIVE",
        listOf(AllocationTargetDto(equity, BigDecimal("0.6")), AllocationTargetDto(bonds, BigDecimal("0.4"))),
        1,
    )
    private val clock = Clock.fixed(Instant.parse("2026-10-09T10:00:00Z"), ZoneOffset.UTC)

    private fun orders(register: FakeRegister, strategy: String? = "BALANCED") =
        PensionFundOrders(register, { strategy }, clock, register.plans)

    private fun operationKey(idempotencyKey: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(idempotencyKey.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    @Test
    fun `a subscription is split by the strategy weights and the legs sum to the amount exactly`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        orders(register).subscribe(contract, BigDecimal("1000.01"), "CZK", "contribution:p-1")
        val legs = register.orders.values.associate { it.fundId to it.amount!! }
        assertThat(legs.getValue(equity)).isEqualByComparingTo("600.01")
        assertThat(legs.getValue(bonds)).isEqualByComparingTo("400.00")
        assertThat(legs.values.fold(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("1000.01")
        assertThat(register.orders.values.map { it.type }.toSet()).containsExactly("SUBSCRIBE")
    }

    @Test
    fun `a retried subscription re-sends the same per-fund keys, so the register buys once`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        orders(register).subscribe(contract, BigDecimal("100"), "CZK", "contribution:p-2")
        orders(register).subscribe(contract, BigDecimal("100"), "CZK", "contribution:p-2")
        assertThat(register.orders).hasSize(2)
        assertThat(register.orders.keys).allSatisfy { assertThat(it).hasSize(64) }
    }

    @Test
    fun `an unregistered strategy is a refusal, never a guess`() {
        val register = FakeRegister(emptyList(), listOf(balanced))
        assertThatThrownBy {
            runBlocking { orders(register, "DYNAMIC").subscribe(contract, BigDecimal.TEN, "CZK", "k") }
        }
            .isInstanceOf(FundAdministrationRefusedException::class.java)
        assertThat(register.orders).isEmpty()
    }

    @Test
    fun `valuation sums holdings at NAV and refuses a holding without a published NAV`(): Unit = runBlocking {
        val register = FakeRegister(
            listOf(
                HoldingDto(equity, BigDecimal("10"), BigDecimal("150"), BigDecimal("1500.00"), "CZK"),
                HoldingDto(bonds, BigDecimal("5"), BigDecimal("100"), BigDecimal("500.00"), "CZK"),
            ),
            listOf(balanced),
        )
        assertThat(orders(register).valuation(contract, "CZK").amount).isEqualByComparingTo("2000.00")

        register.holdings = register.holdings + HoldingDto(UUID.randomUUID(), BigDecimal("1"), null, null, "CZK")
        assertThatThrownBy { runBlocking { orders(register).valuation(contract, "CZK") } }
            .isInstanceOf(FundAdministrationRefusedException::class.java)
            .hasMessageContaining("no published NAV")
    }

    @Test
    fun `valuation refuses a holding in another currency`() {
        val register = FakeRegister(
            listOf(HoldingDto(equity, BigDecimal("1"), BigDecimal("1"), BigDecimal("1"), "EUR")),
            listOf(balanced),
        )
        assertThatThrownBy { runBlocking { orders(register).valuation(contract, "CZK") } }
            .isInstanceOf(FundAdministrationRefusedException::class.java)
    }

    @Test
    fun `a redemption sells pro rata, sells everything at the full value, and refuses more`(): Unit = runBlocking {
        val holdings = listOf(
            HoldingDto(equity, BigDecimal("10"), BigDecimal("150"), BigDecimal("1500.00"), "CZK"),
            HoldingDto(bonds, BigDecimal("5"), BigDecimal("100"), BigDecimal("500.00"), "CZK"),
        )
        val half = FakeRegister(holdings, listOf(balanced))
        val r = orders(half).redeem(contract, BigDecimal("1000"), "CZK", "term:1:redeem")
        assertThat(r).isEqualTo(Redemption("term:1:redeem", BigDecimal("1000.00")))
        val units = half.orders.values.associate { it.fundId to it.units!! }
        assertThat(units.getValue(equity)).isEqualByComparingTo("5")
        assertThat(units.getValue(bonds)).isEqualByComparingTo("2.5")

        val all = FakeRegister(holdings, listOf(balanced))
        orders(all).redeem(contract, BigDecimal("2000"), "CZK", "term:2:redeem")
        assertThat(all.orders.values.map { it.units }).containsExactly(BigDecimal("10"), BigDecimal("5"))

        assertThatThrownBy {
            runBlocking {
                orders(FakeRegister(holdings, listOf(balanced))).redeem(contract, BigDecimal("2000.01"), "CZK", "k")
            }
        }.isInstanceOf(FundAdministrationRefusedException::class.java)
    }

    @Test
    fun `redemption retry preserves the accepted instruction after NAV changes`(): Unit = runBlocking {
        val register = FakeRegister(
            listOf(HoldingDto(equity, BigDecimal("10"), BigDecimal("100"), BigDecimal("1000"), "CZK")),
            listOf(balanced),
        )
        register.loseNextResponse = true
        assertThatThrownBy {
            runBlocking { orders(register).redeem(contract, BigDecimal("500"), "CZK", "retry-redemption") }
        }.hasMessage("accepted order response lost")
        register.holdings = listOf(
            HoldingDto(equity, BigDecimal("10"), BigDecimal("200"), BigDecimal("2000"), "CZK"),
        )
        val result = orders(register).redeem(contract, BigDecimal("500"), "CZK", "retry-redemption")
        assertThat(result.reference).isEqualTo("retry-redemption")
        assertThat(register.orders.values.single().units).isEqualByComparingTo("5")
    }

    @Test
    fun `partial subscription retry keeps the original strategy legs`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        register.loseNextResponse = true
        assertThatThrownBy {
            runBlocking { orders(register).subscribe(contract, BigDecimal("1000"), "CZK", "retry-subscription") }
        }.hasMessage("accepted order response lost")
        orders(register, "A_NEW_STRATEGY").subscribe(contract, BigDecimal("1000"), "CZK", "retry-subscription")
        assertThat(register.orders).hasSize(2)
        val legs = register.orders.values.associate { it.fundId to it.amount!! }
        assertThat(legs.getValue(equity)).isEqualByComparingTo("600")
        assertThat(legs.getValue(bonds)).isEqualByComparingTo("400")
    }

    // Keep the initial lost response, saved provenance and changed-strategy retry in one scenario.
    @Suppress("LongMethod")
    @Test
    fun `contribution snapshot survives order retry`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        register.loseNextResponse = true
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "payment-42",
            ContributionSource.PARTICIPANT,
            null,
            java.time.LocalDate.parse("2026-10-10"),
            Instant.parse("2026-10-11T09:30:00Z"),
        )
        val election = ContributionElectionContext(
            UUID.randomUUID(),
            3,
            "BALANCED",
            java.time.LocalDate.parse("2026-09-01"),
            Instant.parse("2026-08-20T12:00:00Z"),
        )
        val adapter = PensionFundOrders(register, { "BALANCED" }, clock, register.plans) { id, asOf ->
            assertThat(id).isEqualTo(contract)
            assertThat(asOf).isEqualTo(origin.valueDate)
            election
        }
        assertThatThrownBy {
            runBlocking {
                adapter.subscribeContribution(contract, BigDecimal("100.01"), "CZK", "contribution:payment-42", origin)
            }
        }.hasMessage("accepted order response lost")

        val persisted = register.plans.find(operationKey("contribution:payment-42"))
        assertThat(persisted).isNotNull
        assertThat(persisted!!.contributionSnapshot).isEqualTo(
            ContributionAllocationSnapshot(
                origin,
                election.providerEntityId,
                3,
                origin.valueDate,
                "BALANCED",
                balanced.id,
                1,
                election.strategyEffectiveFrom,
                election.strategyElectedAt,
                balanced.allocations,
            ),
        )
        assertThat(persisted.orderKeys).containsExactly(
            PensionFundOrders.legKey("contribution:payment-42", equity),
            PensionFundOrders.legKey("contribution:payment-42", bonds),
        )

        assertThatThrownBy {
            runBlocking {
                adapter.subscribeContribution(
                    contract,
                    BigDecimal("100.01"),
                    "CZK",
                    "contribution:payment-42",
                    origin.copy(contributionId = UUID.randomUUID()),
                )
            }
        }.hasMessage("fund operation key reused for a different contribution")

        register.strategies = listOf(
            balanced.copy(
                allocations = listOf(
                    AllocationTargetDto(equity, BigDecimal("0.2")),
                    AllocationTargetDto(bonds, BigDecimal("0.8")),
                ),
                version = 2,
            ),
        )
        adapter.subscribeContribution(contract, BigDecimal("100.01"), "CZK", "contribution:payment-42", origin)
        assertThat(register.orders).hasSize(2)
        assertThat(register.orders.values.mapNotNull { it.amount }).containsExactly(
            BigDecimal("60.01"),
            BigDecimal("40.00"),
        )
    }

    @Test
    fun `legacy contribution replay preserves saved legs with unknown provenance`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        val operation = "contribution:legacy-payment"
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "legacy-payment",
            ContributionSource.PARTICIPANT,
            null,
            java.time.LocalDate.parse("2026-10-01"),
            Instant.parse("2026-10-02T00:00:00Z"),
        )
        val leg = OrderRequestDto(equity, "SUBSCRIBE", amount = BigDecimal("100.00"))
        val legacyPlan = FundOrderPlan(
            operationKey(operation),
            contract,
            "SUBSCRIBE",
            BigDecimal("100.00"),
            "CZK",
            listOf(leg),
        )
        register.plans.saveIfAbsent(legacyPlan)
        val legacyKey = PensionFundOrders.legKey(operation, equity)
        register.orders[legacyKey] = leg // The old register accepted it; its response was lost.
        val adapter = PensionFundOrders(register, { null }, clock, register.plans) { _, _ ->
            error("legacy replay must not infer today's election")
        }

        adapter.subscribeContribution(contract, BigDecimal("100.00"), "CZK", operation, origin)

        assertThat(register.orders).isEqualTo(mapOf(legacyKey to leg))
        val persisted = requireNotNull(register.plans.find(operationKey(operation)))
        assertThat(persisted.legs).containsExactly(leg)
        assertThat(persisted.contributionSnapshot).isNull()
        assertThat(persisted.contributionProvenanceStatus).isEqualTo(ContributionProvenanceStatus.UNKNOWN)
    }

    @Test
    fun `incomplete employer origin fails before saving or placing orders`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "employer-payment",
            ContributionSource.EMPLOYER,
            null,
            java.time.LocalDate.parse("2026-10-01"),
            Instant.parse("2026-10-02T00:00:00Z"),
        )
        assertThatThrownBy {
            runBlocking { orders(register).subscribeContribution(contract, BigDecimal.TEN, "CZK", "k", origin) }
        }.hasMessage("an employer contribution, and only one, names its employer")
        assertThat(register.plans.find(operationKey("k"))).isNull()
        assertThat(register.orders).isEmpty()
    }

    @Test
    fun `contribution with no contract election fails before reading the fund strategy or placing orders`() {
        val register = FakeRegister(emptyList(), listOf(balanced))
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "payment-no-election",
            ContributionSource.PARTICIPANT,
            null,
            java.time.LocalDate.parse("2026-01-01"),
            Instant.parse("2026-01-02T00:00:00Z"),
        )
        val adapter = PensionFundOrders(register, { null }, clock, register.plans)
        assertThatThrownBy {
            runBlocking { adapter.subscribeContribution(contract, BigDecimal.TEN, "CZK", "k", origin) }
        }.isInstanceOf(FundAdministrationRefusedException::class.java)
            .hasMessageContaining("no strategy election")
        assertThat(register.orders).isEmpty()
    }

    @Test
    fun `unversioned contribution strategy fails closed`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced.copy(version = null)))
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "payment-unversioned-strategy",
            ContributionSource.STATE,
            null,
            java.time.LocalDate.parse("2026-10-01"),
            Instant.parse("2026-10-02T00:00:00Z"),
        )
        val election = ContributionElectionContext(
            UUID.randomUUID(),
            2,
            "BALANCED",
            java.time.LocalDate.parse("2026-09-01"),
            Instant.parse("2026-08-20T12:00:00Z"),
        )
        val adapter = PensionFundOrders(register, { null }, clock, register.plans) { _, _ -> election }
        assertThatThrownBy {
            runBlocking {
                adapter.subscribeContribution(contract, BigDecimal.TEN, "CZK", "unversioned", origin)
            }
        }.isInstanceOf(FundAdministrationRefusedException::class.java)
            .hasMessageContaining("no governed version")
        assertThat(register.plans.find(operationKey("unversioned"))).isNull()
        assertThat(register.orders).isEmpty()
    }

    @Test
    fun `a saved key rejects another request before sending any further order`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        orders(register).subscribe(contract, BigDecimal("100"), "CZK", "same-request")
        assertThatThrownBy {
            runBlocking { orders(register).subscribe(contract, BigDecimal("200"), "CZK", "same-request") }
        }.hasMessage("fund operation key reused for a different request")
        assertThatThrownBy {
            runBlocking { orders(register).subscribe(UUID.randomUUID(), BigDecimal("100"), "CZK", "same-request") }
        }.hasMessage("fund operation key reused for a different request")
        assertThatThrownBy {
            runBlocking { orders(register).redeem(contract, BigDecimal("100"), "CZK", "same-request") }
        }.hasMessage("fund operation key reused for a different request")
        assertThatThrownBy {
            runBlocking { orders(register).subscribe(contract, BigDecimal("100"), "EUR", "same-request") }
        }.hasMessage("fund operation key reused for a different request")
        assertThat(register.orders).hasSize(2)
    }

    @Test
    fun `a reversal re-buys the redeemed amount under its own key`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        orders(register).reverseRedemption(contract, Redemption("transfer-out:x", BigDecimal("50")), "CZK")
        assertThat(register.orders.values.fold(BigDecimal.ZERO) { a, o -> a + o.amount!! }).isEqualByComparingTo("50")
        assertThat(register.orders.keys).doesNotContain(PensionFundOrders.legKey("transfer-out:x", equity))
    }

    @Test
    fun `a payment dated before the first election is decided on the election date and invested`(): Unit = runBlocking {
        val register = FakeRegister(emptyList(), listOf(balanced))
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "payment-early",
            ContributionSource.PARTICIPANT,
            null,
            java.time.LocalDate.parse("2026-08-01"),
            Instant.parse("2026-08-01T09:30:00Z"),
        )
        val election = ContributionElectionContext(
            UUID.randomUUID(),
            3,
            "BALANCED",
            java.time.LocalDate.parse("2026-09-01"),
            Instant.parse("2026-08-20T12:00:00Z"),
        )
        val adapter = PensionFundOrders(register, { "BALANCED" }, clock, register.plans) { _, _ -> election }

        adapter.subscribeContribution(contract, BigDecimal("50.00"), "CZK", "contribution:payment-early", origin)

        val snapshot = register.plans.find(operationKey("contribution:payment-early"))?.contributionSnapshot
        assertThat(snapshot?.decisionDate).isEqualTo(election.strategyEffectiveFrom)
        assertThat(snapshot?.origin?.valueDate).isEqualTo(origin.valueDate)
    }
}
