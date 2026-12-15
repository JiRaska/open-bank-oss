// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.fund

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.pension.application.port.out.ContributionOrderOrigin
import com.openbank.pension.domain.contribution.ContributionSource
import com.openbank.pension.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.vertx.mutiny.sqlclient.Pool
import jakarta.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class FundOrderPlanPersistenceIT {
    @Inject
    lateinit var pool: Pool

    @Inject
    lateinit var mapper: ObjectMapper

    @Test
    fun `new adapter replays persisted instructions after accepted redemption settles`(): Unit = runBlocking {
        val contract = UUID.randomUUID()
        val fund = UUID.randomUUID()
        val accepted = mutableListOf<OrderRequestDto>()
        var settled = false
        var loseResponse = true
        val register = object : FundRegister {
            override suspend fun holdings(contractId: UUID): ContractValuationDto {
                check(!settled) { "retry must not replan from settled holdings" }
                return ContractValuationDto(
                    contractId,
                    listOf(HoldingDto(fund, BigDecimal("10"), BigDecimal("100"), BigDecimal("1000"), "CZK")),
                )
            }
            override suspend fun placeOrder(
                contractId: UUID,
                idempotencyKey: String,
                order: OrderRequestDto,
            ): UnitOrderDto {
                accepted += order
                settled = true
                if (loseResponse) {
                    loseResponse = false
                    error("accepted response lost")
                }
                return UnitOrderDto(fund, "SETTLED")
            }
            override suspend fun strategies(): List<StrategyDto> = error("redemption needs no strategy")
            override suspend fun transactions(contractId: UUID): List<UnitTransactionDto> = emptyList()
        }
        val key = "persisted-redeem:$contract"
        val first = PensionFundOrders(register, { null }, Clock.systemUTC(), PgFundOrderPlans(pool, mapper))
        assertThatThrownBy {
            runBlocking { first.redeem(contract, BigDecimal("1000"), "CZK", key) }
        }.hasMessage("accepted response lost")
        val recreated = PensionFundOrders(register, { null }, Clock.systemUTC(), PgFundOrderPlans(pool, mapper))
        assertThat(recreated.redeem(contract, BigDecimal("1000"), "CZK", key).reference).isEqualTo(key)
        assertThat(accepted).hasSize(2)
        assertThat(accepted[1]).isEqualTo(accepted[0])
    }

    @Test
    fun `concurrent writers and a recreated repository see one immutable plan`(): Unit = runBlocking {
        val key = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val contract = UUID.randomUUID()
        val first = FundOrderPlan(
            key,
            contract,
            "SUBSCRIBE",
            BigDecimal("100"),
            "CZK",
            listOf(OrderRequestDto(UUID.randomUUID(), "SUBSCRIBE", amount = BigDecimal("100"))),
        )
        val second = first.copy(
            legs = listOf(OrderRequestDto(UUID.randomUUID(), "SUBSCRIBE", amount = BigDecimal("100"))),
        )
        val results = listOf(first, second).map { plan ->
            async { PgFundOrderPlans(pool, mapper).saveIfAbsent(plan) }
        }.awaitAll()
        assertThat(results[0]).isEqualTo(results[1])
        val stored = PgFundOrderPlans(pool, mapper).find(key)
        assertThat(stored).isEqualTo(results[0])
        assertThatThrownBy {
            requireNotNull(stored).requireRequest(contract, "SUBSCRIBE", BigDecimal("200"), "CZK")
        }.hasMessage("fund operation key reused for a different request")
    }

    @Test
    fun `legacy contribution replay keeps persisted legs and unknown provenance`(): Unit = runBlocking {
        val contract = UUID.randomUUID()
        val fund = UUID.randomUUID()
        val operation = "contribution:legacy-payment-${UUID.randomUUID()}"
        val leg = OrderRequestDto(fund, "SUBSCRIBE", amount = BigDecimal("125.00"))
        val operationKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest(operation.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val plans = PgFundOrderPlans(pool, mapper)
        val legacy = plans.saveIfAbsent(
            FundOrderPlan(
                operationKey,
                contract,
                "SUBSCRIBE",
                BigDecimal("125.00"),
                "CZK",
                listOf(leg),
            ),
        )
        assertThat(legacy.contributionSnapshot).isNull()
        assertThat(legacy.contributionProvenanceStatus).isEqualTo(ContributionProvenanceStatus.UNKNOWN)

        val legacyKey = PensionFundOrders.legKey(operation, fund)
        val accepted = mutableMapOf(legacyKey to leg)
        val attempts = mutableListOf<String>()
        val register = object : FundRegister {
            override suspend fun holdings(contractId: UUID) = ContractValuationDto(contractId)
            override suspend fun placeOrder(
                contractId: UUID,
                idempotencyKey: String,
                order: OrderRequestDto,
            ): UnitOrderDto {
                attempts += idempotencyKey
                val prior = accepted.putIfAbsent(idempotencyKey, order)
                check(prior == null || prior == order) { "legacy key changed the saved order" }
                return UnitOrderDto(UUID.nameUUIDFromBytes(idempotencyKey.toByteArray()), "PENDING")
            }
            override suspend fun strategies(): List<StrategyDto> = error("legacy plan must not be replanned")
            override suspend fun transactions(contractId: UUID): List<UnitTransactionDto> = emptyList()
        }
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            operation.removePrefix("contribution:"),
            ContributionSource.PARTICIPANT,
            null,
            LocalDate.parse("2026-10-10"),
            Instant.parse("2026-10-11T10:15:00Z"),
        )
        val adapter = PensionFundOrders(
            client = register,
            strategyOf = { null },
            clock = Clock.systemUTC(),
            plans = plans,
            contributionElectionOf = { _, _ -> error("legacy replay cannot infer strategy provenance") },
        )

        adapter.subscribeContribution(contract, BigDecimal("125.00"), "CZK", operation, origin)

        assertThat(attempts).containsExactly(legacyKey)
        assertThat(accepted).isEqualTo(mapOf(legacyKey to leg))
        val replayed = requireNotNull(plans.find(operationKey))
        assertThat(replayed.legs).containsExactly(leg)
        assertThat(replayed.contributionSnapshot).isNull()
        assertThat(replayed.contributionProvenanceStatus).isEqualTo(ContributionProvenanceStatus.UNKNOWN)
    }

    // Keep the DB restart, lost response, changed election and exact replay proof together.
    @Suppress("LongMethod")
    @Test
    fun `contribution provenance survives postgres replay`(): Unit = runBlocking {
        val contract = UUID.randomUUID()
        val equity = UUID.randomUUID()
        val bonds = UUID.randomUUID()
        val strategyId = UUID.randomUUID()
        var strategy = StrategyDto(
            strategyId,
            "BALANCED",
            "ACTIVE",
            listOf(
                AllocationTargetDto(equity, BigDecimal("0.6")),
                AllocationTargetDto(bonds, BigDecimal("0.4")),
            ),
            4,
        )
        var election = ContributionElectionContext(
            UUID.randomUUID(),
            2,
            "BALANCED",
            LocalDate.parse("2026-09-01"),
            Instant.parse("2026-08-20T12:00:00Z"),
        )
        val origin = ContributionOrderOrigin(
            UUID.randomUUID(),
            "incoming-payment-17",
            ContributionSource.EMPLOYER,
            UUID.randomUUID(),
            LocalDate.parse("2026-10-10"),
            Instant.parse("2026-10-11T10:15:00Z"),
        )
        val attempts = mutableListOf<Pair<String, OrderRequestDto>>()
        var accepted = mutableMapOf<String, OrderRequestDto>()
        var loseFirstResponse = true
        val register = object : FundRegister {
            override suspend fun holdings(contractId: UUID) = ContractValuationDto(contractId)

            override suspend fun placeOrder(
                contractId: UUID,
                idempotencyKey: String,
                order: OrderRequestDto,
            ): UnitOrderDto {
                attempts += idempotencyKey to order
                val prior = accepted.putIfAbsent(idempotencyKey, order)
                check(prior == null || prior == order) { "idempotency key reused for changed order" }
                if (loseFirstResponse) {
                    loseFirstResponse = false
                    error("register accepted the first order but its response was lost")
                }
                return UnitOrderDto(UUID.nameUUIDFromBytes(idempotencyKey.toByteArray()), "PENDING")
            }

            override suspend fun strategies() = listOf(strategy)

            override suspend fun transactions(contractId: UUID): List<UnitTransactionDto> = emptyList()
        }
        val operation = "contribution:${origin.paymentId}"
        val operationKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest(operation.toByteArray())
            .joinToString("") { "%02x".format(it) }
        var electionReads = 0
        val first = PensionFundOrders(
            client = register,
            strategyOf = { null },
            clock = Clock.systemUTC(),
            plans = PgFundOrderPlans(pool, mapper),
            contributionElectionOf = { id, date ->
                electionReads++
                assertThat(id).isEqualTo(contract)
                assertThat(date).isEqualTo(origin.valueDate)
                election
            },
        )
        assertThatThrownBy {
            runBlocking {
                first.subscribeContribution(contract, BigDecimal("100.01"), "CZK", operation, origin)
            }
        }.hasMessageContaining("response was lost")

        val persisted = requireNotNull(PgFundOrderPlans(pool, mapper).find(operationKey))
        assertThat(persisted.contributionSnapshot?.origin).isEqualTo(origin)
        assertThat(persisted.contributionSnapshot?.providerEntityId).isEqualTo(election.providerEntityId)
        assertThat(persisted.contributionSnapshot?.jurisdictionPackVersion).isEqualTo(2)
        assertThat(persisted.contributionSnapshot?.strategyVersion).isEqualTo(4)
        assertThat(persisted.contributionSnapshot?.decisionDate).isEqualTo(origin.valueDate)
        assertThat(persisted.orderKeys).containsExactly(
            PensionFundOrders.legKey(operation, equity),
            PensionFundOrders.legKey(operation, bonds),
        )

        // The retry must use the durable snapshot, even if election and strategy changed meanwhile.
        election = election.copy(strategyCode = "NEW", strategyEffectiveFrom = LocalDate.parse("2026-10-10"))
        strategy = strategy.copy(
            name = "NEW",
            version = 5,
            allocations = listOf(
                AllocationTargetDto(equity, BigDecimal("0.1")),
                AllocationTargetDto(bonds, BigDecimal("0.9")),
            ),
        )
        val recreated = PensionFundOrders(
            client = register,
            strategyOf = { null },
            clock = Clock.systemUTC(),
            plans = PgFundOrderPlans(pool, mapper),
            contributionElectionOf = { _, _ ->
                electionReads++
                election
            },
        )
        recreated.subscribeContribution(contract, BigDecimal("100.01"), "CZK", operation, origin)

        assertThat(electionReads).isEqualTo(1)
        assertThat(attempts).hasSize(3)
        assertThat(attempts[0]).isEqualTo(attempts[1])
        assertThat(accepted).hasSize(2)
        assertThat(accepted.values.mapNotNull { it.amount }).containsExactly(
            BigDecimal("60.01"),
            BigDecimal("40.00"),
        )
    }
}
