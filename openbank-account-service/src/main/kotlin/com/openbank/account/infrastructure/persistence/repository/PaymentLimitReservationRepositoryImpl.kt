// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.openbank.account.application.port.`in`.PaymentLimitReservationKey
import com.openbank.account.application.port.`in`.ReservePaymentLimitCommand
import com.openbank.account.application.port.out.PaymentLimitReservationRepository
import com.openbank.account.application.port.out.PaymentLimitReserveOutcome
import com.openbank.account.domain.model.PaymentLimitPolicy
import com.openbank.account.domain.model.PaymentLimitRefusal
import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.account.domain.model.PaymentLimitReservationState
import com.openbank.account.infrastructure.persistence.entity.AccountEntity
import com.openbank.account.infrastructure.persistence.entity.PaymentLimitReservationEntity
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The account row's write lock makes the sum and the insert one step across all replicas. The
 * primary key on `payment_id` is the second guard: a payment id raced against two different
 * accounts fails on the constraint instead of being counted twice.
 */
@ApplicationScoped
class PaymentLimitReservationRepositoryImpl(private val clock: Clock) : PaymentLimitReservationRepository {

    override suspend fun reserve(
        command: ReservePaymentLimitCommand,
        decide: (accountCurrency: CurrencyCode, usedToday: Money) -> PaymentLimitRefusal?,
    ): PaymentLimitReserveOutcome = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.find(AccountEntity::class.java, command.accountId, LockModeType.PESSIMISTIC_WRITE)
                .flatMap { account: AccountEntity? ->
                    if (account == null) {
                        outcome(PaymentLimitReserveOutcome.AccountNotFound)
                    } else {
                        reserveLocked(session, CurrencyCode.of(account.currencyCode), command, decide)
                    }
                }
        }
    }.awaitSuspending()

    private fun reserveLocked(
        session: Mutiny.Session,
        accountCurrency: CurrencyCode,
        command: ReservePaymentLimitCommand,
        decide: (CurrencyCode, Money) -> PaymentLimitRefusal?,
    ): Uni<PaymentLimitReserveOutcome> = session.find(PaymentLimitReservationEntity::class.java, command.paymentId)
        .flatMap { existing: PaymentLimitReservationEntity? ->
            if (existing != null) {
                outcome(PaymentLimitReserveOutcome.Existing(existing.toDomain()))
            } else {
                // A request may have queued before Prague midnight. Charge the day in which it acquires
                // the account lock, using one PostgreSQL-precision instant for both the sum and the row.
                val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
                val dayStart = PaymentLimitPolicy.dayStart(now)
                usedSince(session, command.accountId, accountCurrency, dayStart).flatMap { used ->
                    val refusal = decide(accountCurrency, used)
                    if (refusal != null) {
                        outcome(PaymentLimitReserveOutcome.Refused(refusal))
                    } else {
                        val candidate = PaymentLimitReservation(
                            paymentId = command.paymentId,
                            accountId = command.accountId,
                            amount = command.amount,
                            reservedBy = command.rail,
                            reservedAt = now,
                        )
                        session.persist(PaymentLimitReservationEntity.fromDomain(candidate))
                            .flatMap { outcome(PaymentLimitReserveOutcome.Created(candidate)) }
                    }
                }
            }
        }

    override suspend fun find(key: PaymentLimitReservationKey): PaymentLimitReservation? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.find(PaymentLimitReservationEntity::class.java, key.paymentId)
        }
    }.awaitSuspending()?.takeIf { it.accountId == key.accountId && it.reservedBy == key.rail }?.toDomain()

    override suspend fun settle(
        key: PaymentLimitReservationKey,
        target: PaymentLimitReservationState,
        settledAt: Instant,
    ): Boolean = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createMutationQuery(SETTLE)
                .setParameter("target", target)
                .setParameter("settledAt", settledAt)
                .setParameter("paymentId", key.paymentId)
                .setParameter("accountId", key.accountId)
                .setParameter("rail", key.rail)
                .setParameter("reserved", PaymentLimitReservationState.RESERVED)
                .executeUpdate()
        }
    }.awaitSuspending() > 0

    private fun usedSince(
        session: Mutiny.Session,
        accountId: UUID,
        currency: CurrencyCode,
        dayStart: Instant,
    ): Uni<Money> = session.createSelectionQuery(USED_SINCE, BigDecimal::class.java)
        .setParameter("accountId", accountId)
        .setParameter("released", PaymentLimitReservationState.RELEASED)
        .setParameter("dayStart", dayStart)
        .singleResult
        .map { Money(it, currency) }

    private fun outcome(value: PaymentLimitReserveOutcome): Uni<PaymentLimitReserveOutcome> =
        Uni.createFrom().item(value)

    private companion object {
        const val USED_SINCE =
            "select coalesce(sum(r.amount), 0) from PaymentLimitReservationEntity r " +
                "where r.accountId = :accountId and r.state <> :released and r.reservedAt >= :dayStart"
        const val SETTLE =
            "update PaymentLimitReservationEntity r set r.state = :target, r.settledAt = :settledAt " +
                "where r.paymentId = :paymentId and r.accountId = :accountId " +
                "and r.reservedBy = :rail and r.state = :reserved"
    }
}
