// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.CreditAccountCommand
import com.openbank.balance.application.port.`in`.DebitAccountCommand
import com.openbank.balance.application.port.`in`.GetBalanceQuery
import com.openbank.balance.application.port.`in`.InitializeBalanceCommand
import com.openbank.balance.application.port.`in`.PlaceHoldCommand
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.`in`.SetOverdraftLimitCommand
import com.openbank.balance.application.port.out.AccountStandingPort
import com.openbank.balance.application.port.out.BalanceMovementPort
import com.openbank.balance.application.port.out.BalanceRepository
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.domain.error.BalanceErrorCode
import com.openbank.balance.domain.model.Balance
import com.openbank.balance.domain.model.BalanceEvent
import com.openbank.balance.domain.model.BalanceEventActors
import com.openbank.balance.domain.model.BalanceEventType
import com.openbank.balance.domain.model.BalanceHold
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.event.EventActor
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.OptimisticLockException
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

class BalanceNotFoundException(msg: String) : RuntimeException(msg)
class InsufficientFundsException(msg: String) : RuntimeException(msg)
class HoldNotFoundException(msg: String) : RuntimeException(msg)

class AccountNotCreditableException(detail: String) :
    RuleViolation(
        clientMessage = "The account cannot receive a credit",
        errorCode = BalanceErrorCode.ACCOUNT_NOT_CREDITABLE,
        internalDetail = detail,
    )

class AccountStandingUnavailableException(detail: String) :
    Unavailable(
        clientMessage = "Account standing is temporarily unavailable",
        errorCode = BalanceErrorCode.ACCOUNT_STANDING_UNAVAILABLE,
        internalDetail = detail,
    )

private const val SQLSTATE_UNIQUE_VIOLATION = "23505"
private const val SQLSTATE_LOCK_NOT_AVAILABLE = "55P03"
private const val HOLD_REFERENCE_CONSTRAINT = "uq_balance_holds_reference"
private const val SETTLEMENT_DEBIT_PREFIX = "settlement-debit-"
private const val SETTLEMENT_DEBIT_REVERSAL_PREFIX = "settlement-debit-reversal-"

// The use-case facade necessarily mirrors the BalanceUseCase surface — one function per inbound
// port operation. Splitting it to satisfy a function-count threshold would only scatter the
// transaction-boundary knowledge that keeps these operations consistent.
@Suppress("TooManyFunctions")
@ApplicationScoped
class BalanceService(
    private val balanceRepo: BalanceRepository,
    private val holdRepo: HoldRepository,
    private val movementPort: BalanceMovementPort,
    private val clock: Clock,
    private val accountingClock: AccountingClock = AccountingClock.bank(clock),
    private val standing: AccountStandingPort = AccountStandingPort { true },
) : BalanceUseCase {

    // CDI entry point: injects the production UTC clock. Tests use the primary constructor with a
    // fixed Clock for deterministic timestamps (ADR-0100 Layer 1) — and get the matching accounting
    // clock for free from the default above, so a fixed Clock fixes the accounting day too.
    //
    // No BalanceEventPublisher here since #8510: every event this use case emits is written by the
    // repository layer in the same transaction as the state change (HoldRepository.saveWithEvent /
    // releaseWithEvent, BalanceMovementPort), so a service-level publisher would be a dual write.
    @Inject
    constructor(
        balanceRepo: BalanceRepository,
        holdRepo: HoldRepository,
        movementPort: BalanceMovementPort,
        standing: AccountStandingPort,
    ) : this(
        balanceRepo,
        holdRepo,
        movementPort,
        Clock.systemUTC(),
        standing = standing,
    )

    // Existing tests construct the service with the three ports and the UTC clock. Standing
    // defaults to creditable there so those cases keep covering money movement; the credit
    // standing cases pass the port explicitly.
    constructor(
        balanceRepo: BalanceRepository,
        holdRepo: HoldRepository,
        movementPort: BalanceMovementPort,
    ) : this(
        balanceRepo,
        holdRepo,
        movementPort,
        Clock.systemUTC(),
    )

    /**
     * Attach the not-yet-effective credit tail (#1745). Read per call from the dated projection
     * audit against the current accounting day, so the figure becomes correct on its own the moment
     * the day passes the value date — no roll job has to have run.
     */
    private fun Throwable.isLockTimeout(): Boolean = generateSequence(this) { it.cause }.any { failure ->
        val sql = failure as? SQLException
        sql?.sqlState == SQLSTATE_LOCK_NOT_AVAILABLE ||
            failure.message.orEmpty().contains("lock timeout", ignoreCase = true) ||
            failure.message.orEmpty().contains("($SQLSTATE_LOCK_NOT_AVAILABLE)")
    }

    /**
     * True when the failure chain carries the unique violation of `uq_balance_holds_reference`
     * (V10). Hibernate Reactive adapts the Vert.x PgException into a plain [SQLException] whose
     * sqlState may or may not survive the adaptation, so the check accepts either the 23505
     * sqlState or the "(23505)" marker the server embeds in the message text — and ALWAYS requires
     * the constraint name, so an unrelated unique violation is never swallowed as a dedup replay
     * (same shape as NotificationConsumer.isDeduplicationConflict, #8953).
     */
    private fun Throwable.isHoldReferenceConflict(): Boolean = generateSequence(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any {
            it.message?.contains(HOLD_REFERENCE_CONSTRAINT) == true &&
                (it.sqlState == SQLSTATE_UNIQUE_VIOLATION || it.message.orEmpty().contains("(23505)"))
        }

    private suspend fun withValueDateBasis(balance: Balance): Balance = balance.copy(
        notYetEffectiveCredit = balanceRepo.sumNotYetEffectiveCredit(
            balance.accountId,
            balance.currency,
            accountingClock.today(),
        ),
    )

    override suspend fun getBalance(query: GetBalanceQuery): Balance {
        val currency = query.currency ?: "CZK"
        val current = balanceRepo.findByAccountIdAndCurrency(query.accountId, currency)
            ?: throw BalanceNotFoundException("Balance not found for account=${query.accountId} currency=$currency")

        // Live read: carry the value-date basis so `effectiveAvailable` excludes a posted-but-not-yet-
        // effective credit. The point-in-time branch below needs no such treatment — it rewinds the
        // whole future tail explicitly, so adding this on top would subtract the credit twice.
        val asOf = query.asOf ?: return withValueDateBasis(current)

        // Point-in-time (ADR-0039): rewind the current booked balance by the deltas booked strictly
        // after `asOf`, read from the dated ledger-projection audit. Holds are current-state and have
        // no historical meaning, so a point-in-time snapshot carries no reservation/pending and reports
        // available == booked. With the projection ledger empty (projection disabled, or no movement
        // after asOf) the future sum is ZERO and this returns the current booked figure unchanged.
        val futureDelta = balanceRepo.sumBookedDeltaAfter(query.accountId, currency, asOf)
        val bookedAsOf = current.bookedAmount - futureDelta
        return current.copy(
            bookedAmount = bookedAsOf,
            availableAmount = bookedAsOf,
            reservedAmount = java.math.BigDecimal.ZERO,
            pendingAmount = java.math.BigDecimal.ZERO,
        )
    }

    override suspend fun getBalances(accountId: UUID): List<Balance> =
        balanceRepo.findAllByAccountId(accountId).map { withValueDateBasis(it) }

    /**
     * Active (not yet released, not expired) holds against the account — the read behind the
     * assistant's `get_balance_holds` MCP tool, which agent-service's dispatch had been calling
     * against an endpoint that did not exist. Pure delegation: no projection hydration, no cover
     * logic — a hold is a fact about the reservation table, not about the value-date basis.
     */
    override suspend fun listHolds(accountId: UUID): List<BalanceHold> = holdRepo.findActiveByAccountId(accountId)

    override suspend fun placeHold(cmd: PlaceHoldCommand): BalanceHold {
        // Idempotent replay (ADR-0287, #8351): the referenceId names one durable business fact, so a
        // retried placeHold with the same (accountId, currency, referenceId) replays the ORIGINAL
        // hold with no second reservation and no second event. The check runs BEFORE the balance
        // guard on purpose: a replay arriving after funds moved must still return the original hold,
        // not fail with insufficient funds. `uq_balance_holds_reference` (V14) is the race backstop.
        holdRepo.findByNaturalKey(cmd.accountId, cmd.currency, cmd.referenceId)?.let { return it.replayFor(cmd) }

        return try {
            holdRepo.withReservationLock(cmd.accountId, cmd.currency) {
                val existing = holdRepo.findByNaturalKey(cmd.accountId, cmd.currency, cmd.referenceId)
                existing?.replayFor(cmd) ?: reserveNewHold(cmd)
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // A lock wait past lock_timeout is retryable. The hold was not written (#19254).
            if (e.isLockTimeout()) {
                throw Unavailable(
                    clientMessage = "The balance hold could not take the pocket lock in time",
                    internalDetail = "lock timeout placing hold for account ${cmd.accountId}",
                    cause = e,
                )
            }
            // A unique-key loser must read the winner only after the write transaction rolled back.
            // Hibernate Reactive can wrap the conflict, so recognize the specific constraint.
            val possibleReplay = e.isHoldReferenceConflict() ||
                (cmd.synthetic && generateSequence<Throwable>(e) { it.cause }.any { it is OptimisticLockException })
            if (!possibleReplay) throw e
            holdRepo.findByNaturalKey(cmd.accountId, cmd.currency, cmd.referenceId)?.replayFor(cmd) ?: throw e
        }
    }

    private suspend fun reserveNewHold(cmd: PlaceHoldCommand): BalanceHold {
        // The cover decision (#1745). Hydrating the value-date basis here is what actually stops a
        // posted-but-not-yet-effective credit being spent: `withReservation` guards on
        // `effectiveAvailable()`, and without this the tail is ZERO and the guard sees the raw
        // receipt-dated figure — which is the current, defective behaviour.
        val balance = withValueDateBasis(
            balanceRepo.findByAccountIdAndCurrency(cmd.accountId, cmd.currency)
                ?: throw BalanceNotFoundException("Balance not found for account=${cmd.accountId}"),
        )

        val updated = try {
            balance.withReservation(cmd.amount.amount).copy(updatedAt = OffsetDateTime.now(clock))
        } catch (e: IllegalArgumentException) {
            // The identical attempt may have reserved the last available funds after our first read.
            if (cmd.synthetic) {
                val concurrentHold = holdRepo.findByNaturalKey(cmd.accountId, cmd.currency, cmd.referenceId)
                if (concurrentHold != null) return concurrentHold.replayFor(cmd)
            }
            throw InsufficientFundsException(e.message ?: "Insufficient funds")
        }

        val now = OffsetDateTime.now(clock)
        val hold = BalanceHold(
            id = Ids.newId(),
            accountId = cmd.accountId,
            amount = cmd.amount.amount,
            currency = cmd.currency,
            reason = cmd.reason,
            referenceId = cmd.referenceId,
            expiresAt = cmd.ttlSeconds?.let(now::plusSeconds),
            createdAt = now,
            releasedAt = null,
            synthetic = cmd.synthetic,
        )
        // Transactional outbox (#8510): the balance reservation, the hold row and the HOLD_PLACED
        // event commit in ONE transaction — no event is written for a hold that never landed, and
        // no hold lands without its event.
        return holdRepo.saveWithEvent(
            hold,
            updated,
            BalanceEvent(
                eventId = Ids.randomId(),
                eventType = BalanceEventType.HOLD_PLACED,
                accountId = cmd.accountId,
                currency = cmd.currency,
                amount = cmd.amount.amount,
                bookedAmount = updated.bookedAmount,
                availableAmount = updated.availableAmount,
                reservedAmount = updated.reservedAmount,
                occurredAt = OffsetDateTime.now(clock),
                actorId = BalanceEventActors.API,
                actorType = EventActor.TYPE_SYSTEM,
                sourceService = "balance-service",
            ),
        )
    }

    private fun BalanceHold.replayFor(cmd: PlaceHoldCommand): BalanceHold {
        if (synthetic != cmd.synthetic || (synthetic && !matchesSyntheticTerms(cmd))) {
            throw ResourceConflictException(
                "Hold reference is already bound to another reservation",
                "HOLD_REFERENCE_CONFLICT",
            )
        }
        return this
    }

    private fun BalanceHold.matchesSyntheticTerms(cmd: PlaceHoldCommand): Boolean =
        amount.compareTo(cmd.amount.amount) == 0 &&
            reason == cmd.reason &&
            expiresAt?.let { Duration.between(createdAt, it).seconds } == cmd.ttlSeconds

    override suspend fun releaseHold(cmd: ReleaseHoldCommand): BalanceHold {
        val hold = holdRepo.findById(cmd.holdId)
            ?: throw HoldNotFoundException("Hold ${cmd.holdId} not found")
        if (hold.synthetic && hold.accountId !in cmd.syntheticAccountIds) {
            throw HoldNotFoundException("Hold ${cmd.holdId} not found")
        }
        if (hold.releasedAt != null) return hold
        require(hold.reason !in LegalFundsService.LEGAL_HOLD_REASONS || cmd.legalWorkflow) {
            "legal holds require booked settlement or the legal maker-checker workflow"
        }

        val balance = balanceRepo.findByAccountIdAndCurrency(hold.accountId, hold.currency)
            ?: throw BalanceNotFoundException("Balance not found")

        val updated = balance.releaseReservation(hold.amount).copy(updatedAt = OffsetDateTime.now(clock))
        val released = hold.copy(releasedAt = OffsetDateTime.now(clock))

        // Transactional outbox (#8510): release + balance + HOLD_RELEASED in ONE transaction.
        return holdRepo.releaseWithEvent(
            released,
            updated,
            BalanceEvent(
                eventId = UUID.randomUUID(),
                eventType = BalanceEventType.HOLD_RELEASED,
                accountId = hold.accountId,
                currency = hold.currency,
                amount = hold.amount,
                bookedAmount = updated.bookedAmount,
                availableAmount = updated.availableAmount,
                reservedAmount = updated.reservedAmount,
                occurredAt = OffsetDateTime.now(clock),
                actorId = BalanceEventActors.API,
                actorType = EventActor.TYPE_SYSTEM,
                sourceService = "balance-service",
            ),
        )
    }

    override suspend fun credit(cmd: CreditAccountCommand): Balance {
        // Idempotent: a retried credit with the same referenceId returns the same balance and is NOT
        // re-applied. The BALANCE_UPDATED outbox row is written by the port impl inside the mutation's
        // own transaction (#8510), and only on the first application — a replay writes nothing, so it
        // never double-counts in downstream projections either.
        //
        // Standing is checked only before the first application. A replay of a credit that already
        // landed must still succeed after the account is closed; refusing it would make a lost
        // response look like a new refusal while the money stayed credited (#19363).
        if (!movementPort.creditAlreadyApplied(cmd.accountId, cmd.currency, cmd.referenceId) &&
            !restoresAppliedDebit(cmd)
        ) {
            when (standing.mayCredit(cmd.accountId)) {
                true -> Unit
                false -> throw AccountNotCreditableException(
                    "Account ${cmd.accountId} cannot receive a credit",
                )
                null -> throw AccountStandingUnavailableException(
                    "Account standing is temporarily unavailable",
                )
            }
        }
        return movementPort.applyCredit(
            cmd.accountId,
            cmd.currency,
            cmd.referenceId,
            cmd.amount.amount,
            BalanceEventActors.API,
        ).balance
    }

    /**
     * Settlement reverses a debit by crediting `settlement-debit-reversal-<id>` after
     * `settlement-debit-<id>` landed. That credit returns money already taken. Refusing it
     * because standing later denies a new credit would leave the payer debited.
     */
    private suspend fun restoresAppliedDebit(cmd: CreditAccountCommand): Boolean {
        val settlementId = cmd.referenceId.removePrefix(SETTLEMENT_DEBIT_REVERSAL_PREFIX)
        if (settlementId == cmd.referenceId || settlementId.isEmpty()) return false
        val debited = movementPort.appliedDebitAmount(
            cmd.accountId,
            cmd.currency,
            "$SETTLEMENT_DEBIT_PREFIX$settlementId",
        ) ?: return false
        return debited.compareTo(cmd.amount.amount) == 0
    }

    override suspend fun debit(cmd: DebitAccountCommand): Balance {
        // Idempotent (see credit). The overdraft guard runs only on the first application; a duplicate
        // returns the already-debited balance without re-checking funds or writing a second event.
        return try {
            movementPort.applyDebit(
                cmd.accountId,
                cmd.currency,
                cmd.referenceId,
                cmd.amount.amount,
                BalanceEventActors.API,
            ).balance
        } catch (e: IllegalArgumentException) {
            throw InsufficientFundsException(e.message ?: "Insufficient funds")
        }
    }

    override suspend fun initializeBalance(cmd: InitializeBalanceCommand): Balance {
        val existing = balanceRepo.findByAccountIdAndCurrency(cmd.accountId, cmd.currency)
        if (existing != null) return existing

        val balance = Balance(
            id = UUID.randomUUID(),
            accountId = cmd.accountId,
            currency = cmd.currency,
            bookedAmount = cmd.initialAmount.amount,
            availableAmount = cmd.initialAmount.amount,
            reservedAmount = java.math.BigDecimal.ZERO,
            pendingAmount = java.math.BigDecimal.ZERO,
            updatedAt = OffsetDateTime.now(clock),
            version = 0,
            arrangedOverdraftLimit = cmd.arrangedOverdraftLimit.amount,
        )
        return balanceRepo.save(balance)
    }

    override suspend fun setOverdraftLimit(cmd: SetOverdraftLimitCommand): Balance {
        val balance = balanceRepo.findByAccountIdAndCurrency(cmd.accountId, cmd.currency)
            ?: throw BalanceNotFoundException("Balance not found for account=${cmd.accountId} currency=${cmd.currency}")

        val updated = balance.copy(
            arrangedOverdraftLimit = cmd.arrangedOverdraftLimit.amount,
            updatedAt = OffsetDateTime.now(clock),
            version = balance.version + 1,
        )
        return balanceRepo.update(updated)
    }
}
