// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.domain.payment.SettlementScope
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.synthetic.SyntheticTransferDirection
import com.openbank.libs.temporal.TemporalConfig
import com.openbank.transaction.application.port.`in`.GetTransactionQuery
import com.openbank.transaction.application.port.`in`.InitiateTransactionCommand
import com.openbank.transaction.application.port.`in`.ListTransactionsQuery
import com.openbank.transaction.application.port.`in`.ReverseTransactionCommand
import com.openbank.transaction.application.port.`in`.TransactionUseCase
import com.openbank.transaction.application.port.out.FxRatePort
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.application.workflow.PaymentWorkflow
import com.openbank.transaction.application.workflow.outcomeWithin
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.saga.SagaState
import com.openbank.transaction.domain.settlement.SettlementDateResolver
import com.openbank.transaction.domain.settlement.SettlementDates
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.Tracer
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.vertx.pgclient.PgException
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.inject.Provider
import jakarta.persistence.PersistenceException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.UUID

@ApplicationScoped
class TransactionService(
    private val transactionRepository: TransactionRepository,
    private val eventPublisher: TransactionEventPublisher,
    private val fxRatePort: FxRatePort,
    private val temporalConfig: TemporalConfig,
    // Provider, not WorkflowClient: the producer's lazy evaluates on FIRST injection and
    // WorkflowServiceStubs connects eagerly, so a direct injection dials the Temporal
    // frontend when this bean is created — including for READ paths that never use it.
    // Provider.get() defers the dial to the first payment initiation. This is what lets
    // the service boot (and serve reads) with no Temporal reachable; the perf read-baseline
    // lane relies on it (perf/scenarios.yaml: transaction-read-baseline).
    private val workflowClient: Provider<WorkflowClient>,
    private val clock: Clock,
) : TransactionUseCase {

    /**
     * Field injection keeps the public constructor used by existing unit tests stable while
     * making the trace provider replaceable in the assertion-backed integration contract.
     */
    @Inject
    lateinit var tracer: Tracer

    @Inject
    lateinit var accountBookings: com.openbank.transaction.application.port.out.AccountBookingPort

    @Inject
    lateinit var branchDispatch: com.openbank.transaction.application.workflow.BranchPaymentDispatch

    @Inject
    lateinit var branchReversals: BranchReversalService

    /**
     * Public constructor kept stable for the unit tests that construct this class by hand
     * with a mock WorkflowClient (Provider wraps it without changing their call sites).
     */
    constructor(
        transactionRepository: TransactionRepository,
        eventPublisher: TransactionEventPublisher,
        fxRatePort: FxRatePort,
        temporalConfig: TemporalConfig,
        workflowClient: WorkflowClient,
        clock: Clock,
    ) : this(
        transactionRepository,
        eventPublisher,
        fxRatePort,
        temporalConfig,
        Provider { workflowClient },
        clock,
    )

    @Inject
    constructor(
        transactionRepository: TransactionRepository,
        eventPublisher: TransactionEventPublisher,
        fxRatePort: FxRatePort,
        temporalConfig: TemporalConfig,
        workflowClient: Provider<WorkflowClient>,
    ) : this(
        transactionRepository,
        eventPublisher,
        fxRatePort,
        temporalConfig,
        workflowClient,
        Clock.systemUTC(),
    )

    companion object {
        private const val TRANSACTION_INITIATED_EVENT = "openbank.transactions.transaction.initiated"
        private const val TRANSACTION_REVERSED_EVENT = "openbank.transactions.transaction.reversed"

        /** A request waits this long for its workflow, then answers with the stored row. */
        private val WORKFLOW_WAIT: Duration = Duration.ofSeconds(60)

        // The completed/failed event types moved with the terminal write into
        // PaymentActivitiesImpl (#4238) — they are emitted by the workflow, not by this caller.
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun initiateTransaction(command: InitiateTransactionCommand): Transaction {
        val span = activeTracer().spanBuilder("transaction.initiate")
            .setSpanKind(SpanKind.INTERNAL)
            .startSpan()
        try {
            return initiateTransactionInternal(command).also {
                // A controlled vocabulary: neither amount, account, party, description nor idempotency key.
                span.setAttribute("openbank.transaction.status", it.status.name)
            }
        } catch (error: Exception) {
            span.recordException(error)
            throw error
        } finally {
            span.end()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun activeTracer(): Tracer =
        if (this::tracer.isInitialized) tracer else GlobalOpenTelemetry.getTracer("openbank-transaction-service")

    // Existing orchestration stays deliberately contiguous; extracting it only to host the
    // span boundary must not alter payment/Temporal sequencing.
    @Suppress("LongMethod")
    private suspend fun initiateTransactionInternal(command: InitiateTransactionCommand): Transaction {
        val existing = transactionRepository.findByIdempotencyKey(command.idempotencyKey)
        if (existing != null) {
            return existing.requireSameRequest(command)
                .verifyReplayOrigin(command.synthetic, command.syntheticBankDate())
        }

        val currency = CurrencyCode.of(command.currencyCode)
        // Normalize the principal to the currency's minor units at the booking ingest (ADR-0108).
        // A rail may hand us a wide-scale decimal (e.g. 123.000000 persisted by domestic/SEPA) that
        // Money's strict scale invariant would reject with 400, stranding settlement. Rounding here
        // — the single chokepoint every REST and Kafka booking flows through — makes the API robust
        // to ANY caller (domestic, SEPA, SEPA-instant, welcome-bonus, future rails) instead of each
        // sender having to setScale() itself. The FX/settlement leg in resolveSettlement already
        // normalizes its own amounts; Money's constructor invariant stays as a backstop.
        val normalizedAmount = RoundingPolicy.LEDGER_POSTING.round(command.amount, currency)
        val amount = Money.of(normalizedAmount, command.currencyCode)
        // Business-rule violation (well-formed request, value breaks an invariant) ->
        // IllegalStateException maps to 422 via openbank-libs CommonExceptionMappers, in
        // contrast to IllegalArgumentException (malformed input) which maps to 400.
        check(amount.isPositive()) { "Amount must be positive" }

        // Non-repudiation gate (ADR-0021): a CUSTOMER-initiated movement must carry either the
        // consumed, device-signed SCA challenge that authorised it, or a documented exemption
        // (PSD2 RTS Art. 15 own-account transfers). Bank/system postings (no customer party —
        // interest, fees, clearing) are out of SCA scope by definition.
        if (command.initiatedByPartyId != null) {
            require(command.scaChallengeId != null || !command.scaExemption.isNullOrBlank()) {
                "Customer-initiated transaction requires an SCA challenge or a documented exemption"
            }
        }

        val (fxRate, baseAmount) = resolveSettlement(amount, command.settlementCurrencyCode, command.settlementAmount)

        // Own-account TRANSFER (checking <-> savings, pocket moves) never goes through
        // SettlementDateResolver's cutoff/business-day rules. Those rules exist for payments that
        // leave the bank on an external rail with a real submission deadline and a clearing
        // calendar; a TRANSFER never leaves the ledger. Routing it through the same resolver meant
        // a transfer submitted after the 16:00 cutoff — or on a Friday evening at all — booked on
        // the next business day, so the money "arrived" in the app immediately (optimistic UI) but
        // was not actually spendable until Monday: balance-service's effectiveAvailable() correctly
        // excludes a not-yet-effective credit, so the reverse transfer back out then failed 422
        // insufficient-funds and the optimistic UI reverted a few seconds later — reported directly
        // as "I moved money into savings and now can't move it back, this can't work like this."
        // Same-day for both legs: an internal transfer has no clearing window to miss.
        //
        // `rail == null` is the discriminator, NOT the type alone. openbank-sepa-payment books its
        // settlement leg as type=TRANSFER with rail=SEPA_CT (the other three rails --
        // domestic-payment, sepa-instant, swift -- book DEBIT, so SEPA is the odd one out). On type
        // alone this branch would force every SEPA credit transfer to same-day and bypass exactly
        // the cutoff and business-day rules the paragraph above says it must not touch: money that
        // really does leave the bank on an external rail with a real clearing calendar. An
        // own-account move carries no rail -- customer-edge sets none on any of its three TRANSFER
        // payloads -- so the pair (TRANSFER, no rail) is what "never leaves the ledger" actually
        // means here.
        // Money that never reaches a scheme must not be dated by one. The original guard here only
        // covered (TRANSFER, no rail), which left every other in-house booking rolling against the
        // CERTIS calendar: an openbank-to-openbank domestic payment (rail=DOMESTIC, but with an
        // internal payee leg), the welcome bonus (type=CREDIT), and reversals. Verified in the
        // sandbox ledger — a bonus granted 08:31 on a Saturday booked on the Monday, and in-house
        // "Interní převod" debits made after 16:00 booked the next business day, on a clearing
        // calendar the money never touched. See [SettlementScope] for why the payee leg, and not
        // the rail, is what decides this.
        val staysInTheBank = (command.type == TransactionType.TRANSFER && command.rail == null) ||
            SettlementScope.staysInTheBank(command.rail, hasInternalPayee = command.targetAccountId != null)
        val dates = if (staysInTheBank) {
            val bankNow = Instant.now(clock).atZone(SettlementDateResolver.BANK_ZONE)
            validateSyntheticTransferWindow(command, bankNow)
            val today = bankNow.toLocalDate()
            SettlementDates(bookingDate = today, valueDate = today)
        } else {
            SettlementDateResolver.resolve(
                now = Instant.now(clock),
                paymentCurrency = amount.currency.code,
                settlementCurrency = baseAmount.currency.code,
                requestedValueDate = command.valueDate,
            )
        }

        val sourceContext = command.sourceAccountId?.let {
            accountBookings.context(it, command.synthetic, amount.currency)
        }
        val targetContext = command.targetAccountId?.let {
            accountBookings.context(it, command.synthetic, amount.currency)
        }
        refuseUncreditableTarget(command)
        validateBranchRoute(command, sourceContext, targetContext, amount, baseAmount)

        val transaction = Transaction(
            id = UUID.randomUUID(),
            referenceNumber = generateReferenceNumber(),
            type = command.type,
            sourceAccountId = command.sourceAccountId,
            targetAccountId = command.targetAccountId,
            amount = amount,
            fxRate = fxRate,
            baseAmount = baseAmount,
            status = TransactionStatus.PENDING,
            description = command.description,
            valueDate = dates.valueDate,
            bookingDate = dates.bookingDate,
            initiatedAt = Instant.now(clock),
            completedAt = null,
            failedAt = null,
            failureReason = null,
            idempotencyKey = command.idempotencyKey,
            version = 0L,
            initiatedByPartyId = command.initiatedByPartyId,
            scaChallengeId = command.scaChallengeId,
            scaExemption = command.scaExemption,
            rail = command.rail,
            instructionType = command.instructionType,
            reversalOf = command.reversalOf,
            isReversal = command.type == TransactionType.REVERSAL,
            synthetic = command.synthetic,
            sourceBookingContext = sourceContext,
            targetBookingContext = targetContext,
        )

        val saved = try {
            transactionRepository.save(
                transaction = transaction,
                outboxMessage = OutboxMessage(
                    aggregateId = transaction.id,
                    eventType = TRANSACTION_INITIATED_EVENT,
                    payload = eventPublisher.initiatedPayload(transaction),
                    synthetic = transaction.synthetic,
                ),
            )
        } catch (e: PersistenceException) {
            return recoverConcurrentReplay(e, command)
        } catch (e: PgException) {
            return recoverConcurrentReplay(e, command)
        }

        if (listOfNotNull(saved.sourceBookingContext, saved.targetBookingContext).any { it.mode == "BRANCH" }) {
            branchDispatch.start(saved.id)
            return transactionRepository.findById(saved.id) ?: saved
        }

        // ADR-0120 Phase 5: Temporal is the sole orchestrator — PaymentSagaOrchestrator removed.
        // Starting the workflow is a blocking Temporal client call, so it runs on the IO dispatcher.
        val state: SagaState? = withContext(Dispatchers.IO) {
            val stub = workflowClient.get().newUntypedWorkflowStub(
                PaymentWorkflow::class.java.simpleName,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(temporalConfig.taskQueue())
                    .setWorkflowId("payment-${saved.id}")
                    .build(),
            )
            stub.start(saved.id)
            // Null: still open. The caller gets the stored PENDING row, and a replay of its key returns
            // the outcome later.
            stub.outcomeWithin(WORKFLOW_WAIT)
        }

        // #4238: the terminal status write and its outbox message are NOT done here. The workflow
        // owns them (PaymentWorkflowImpl's markCompleted/markFailed activity), so the record of a
        // settlement is as durable as the settlement itself — losing this request can no longer
        // strand a settled transaction on PENDING. By the time the workflow has a result, that activity
        // has committed, so re-reading the row is the whole of this method's remaining job: it reports
        // the state the workflow persisted rather than computing a second one. The DB row stays the
        // single source of truth for status.
        return transactionRepository.findById(saved.id)
            ?: error("Transaction ${saved.id} vanished while its payment workflow ran (state=$state)")
    }

    override suspend fun getTransaction(query: GetTransactionQuery): Transaction =
        transactionRepository.findById(query.transactionId)
            ?: throw TransactionNotFoundException("Transaction not found: ${query.transactionId}")

    override suspend fun reverseTransaction(command: ReverseTransactionCommand): Transaction {
        val original = transactionRepository.findById(command.originalTransactionId)
        // Idempotency: return the existing reversal in the same origin context.
        val existing = transactionRepository.findByIdempotencyKey(command.idempotencyKey)
        if (existing != null) {
            check(existing.isReversal && existing.reversalOf == command.originalTransactionId) {
                "Idempotency key belongs to a different reversal"
            }
            return existing.verifyReplayOrigin(original?.synthetic == true)
        }

        requireNotNull(original) { "Transaction ${command.originalTransactionId} not found" }
        if (listOfNotNull(original.sourceBookingContext, original.targetBookingContext).any { it.mode == "BRANCH" }) {
            return branchReversals.reverse(original, command)
        }
        check(original.status == TransactionStatus.COMPLETED) {
            "Cannot reverse a ${original.status} transaction"
        }
        val targetAccountId = checkNotNull(original.sourceAccountId) {
            "Cannot reverse transaction ${original.id}: no source account"
        }
        // Outside branch mode a reversal credits the payer and does not debit the payee.
        // Refusing a two-sided booking keeps the amount from sitting with both customers
        // until the product decides what that reversal should do (#19362).
        check(original.targetAccountId == null) {
            "Cannot reverse transaction ${original.id}: a transfer with two customer accounts is refused outside branch mode"
        }
        // Refuse before the original becomes REVERSED. Initiate checks the same standing, but only
        // after that status write, so a later refusal would leave the original reversed and unrefunded.
        accountBookings.requireTargetCreditable(targetAccountId, original.synthetic)

        // Mark original as reversed AND announce it (#8745 finding 1): this was the only terminal
        // transition with no event — the reversal's transaction.initiated announces THAT a reversal
        // happened, but a consumer projecting status held the ORIGINAL at COMPLETED permanently.
        // The row and the outbox event commit atomically (update's two-arg overload), the same
        // transactional-outbox shape the workflow's terminal writes use.
        val reversed = original.reverse()
        transactionRepository.update(
            reversed,
            OutboxMessage(
                aggregateId = reversed.id,
                eventType = TRANSACTION_REVERSED_EVENT,
                payload = eventPublisher.reversedPayload(reversed, command.reason),
                synthetic = reversed.synthetic,
            ),
        )

        // Initiate reversal credit — flows through the normal saga as an incoming credit
        // (sourceAccountId=null → no balance cover needed; DEBIT cash-clearing, CREDIT deposit-control)
        return initiateTransaction(
            InitiateTransactionCommand(
                idempotencyKey = command.idempotencyKey,
                type = TransactionType.REVERSAL,
                sourceAccountId = original.targetAccountId.takeIf {
                    original.sourceBookingContext?.mode == "BRANCH" && original.targetBookingContext?.mode == "BRANCH"
                },
                targetAccountId = targetAccountId,
                amount = original.amount.amount,
                currencyCode = original.amount.currency.code,
                description = "Reversal: ${command.reason}",
                valueDate = java.time.LocalDate.now(clock),
                initiatedBy = UUID.fromString("00000000-0000-0000-0000-000000000001"),
                reversalOf = original.id,
                synthetic = original.synthetic,
            ),
        )
    }

    override suspend fun listTransactions(query: ListTransactionsQuery): CursorPage<Transaction> {
        val afterId = query.afterCursor?.let(::transactionIdOf)
        val transactions = transactionRepository.findByAccountId(query.accountId, query.limit + 1, afterId)
        val hasNext = transactions.size > query.limit
        val page = if (hasNext) transactions.dropLast(1) else transactions
        val nextCursor = if (hasNext) CursorEncoder.encode(page.last().id.toString()) else null
        return CursorPage(
            data = page,
            pagination = PageInfo(
                limit = query.limit,
                hasNextPage = hasNext,
                nextCursor = nextCursor,
            ),
        )
    }

    // Resolves the settlement (account/booking) leg of a payment. When the customer settles in the
    // same currency the payment is denominated in, there is no FX (identity base amount, null rate).
    // Otherwise the account is debited in the settlement currency, so we convert the payment amount
    // payment->settlement via fx-service (askRate, matching the fx-service convert convention) and
    // carry the applied rate for the ledger's cross-currency (four-legged) FX posting.
    private suspend fun resolveSettlement(
        amount: Money,
        settlementCurrencyCode: String?,
        settlementAmount: java.math.BigDecimal? = null,
    ): Pair<java.math.BigDecimal?, Money> {
        val paymentCcy = amount.currency.code
        val settlementCcy = settlementCurrencyCode?.takeIf { it.isNotBlank() } ?: paymentCcy
        if (settlementCcy == paymentCcy) return null to amount

        val settlement = CurrencyCode.of(settlementCcy)

        // Sell-specified (ADR-0107 pocket sweep): the caller fixes the settlement (sell)
        // amount — the full source-pocket balance — so the debit zeroes the pocket exactly.
        // The applied rate is implied (settlement / payment); the bank keeps the spread in
        // the FX-position GL, as on the derived path.
        settlementAmount?.takeIf { it.signum() > 0 }?.let { sell ->
            val base = RoundingPolicy.LEDGER_POSTING.round(sell, settlement)
            val impliedRate = RoundingPolicy.FX_RATE.divide(base, amount.amount)
            return impliedRate to Money.of(base, settlementCcy)
        }

        val rate = fxRatePort.getRate(paymentCcy, settlementCcy)
            ?: throw FxRateUnavailableException("No FX rate quoted for $paymentCcy/$settlementCcy")
        val baseAmount = RoundingPolicy.LEDGER_POSTING.round(amount.amount.multiply(rate.askRate), settlement)
        return rate.askRate to Money.of(baseAmount, settlementCcy)
    }

    /**
     * The loser of a concurrent duplicate-submission race: both contenders passed the replay
     * check before either committed, and this transaction died on the global registry primary key.
     * Recover to the same contract as the sequential path — return the winner's transaction and
     * start no second payment workflow. Anything that is not the idempotency-key conflict
     * propagates untouched.
     */
    private suspend fun recoverConcurrentReplay(e: RuntimeException, command: InitiateTransactionCommand): Transaction {
        if (!TransactionIdempotencyConflict.isConflict(e)) throw e
        return transactionRepository.findByIdempotencyKey(command.idempotencyKey)
            ?.requireSameRequest(command)
            ?.verifyReplayOrigin(command.synthetic, command.syntheticBankDate()) ?: throw e
    }

    private fun Transaction.verifyReplayOrigin(
        expectedSynthetic: Boolean,
        expectedBankDate: LocalDate? = null,
    ): Transaction {
        if (synthetic != expectedSynthetic) {
            throw ResourceConflictException("Idempotency key is bound to a different transaction origin")
        }
        if (expectedBankDate != null && valueDate != expectedBankDate) {
            throw ResourceConflictException("Idempotency key is bound to a different synthetic transfer bank date")
        }
        return this
    }

    private fun generateReferenceNumber(): String {
        val timestamp = clock.millis().toString()
        val random = (1000..9999).random()
        return "TXN$timestamp$random"
    }
}

// 300-second canary Job deadline plus its 5-second HTTP timeout.
private const val SYNTHETIC_OUTBOUND_MARGIN_SECONDS = 305L
private val SYNTHETIC_OUTBOUND_MARGIN = Duration.ofSeconds(SYNTHETIC_OUTBOUND_MARGIN_SECONDS)

private fun validateSyntheticTransferWindow(command: InitiateTransactionCommand, bankNow: ZonedDateTime) {
    val direction = command.syntheticTransferDirection ?: return
    check(command.valueDate == bankNow.toLocalDate()) { "Synthetic transfer bank date changed before booking" }
    if (direction == SyntheticTransferDirection.OUTBOUND) {
        val bankMidnight = bankNow.toLocalDate().plusDays(1).atStartOfDay(bankNow.zone)
        check(Duration.between(bankNow, bankMidnight) > SYNTHETIC_OUTBOUND_MARGIN) {
            "Synthetic transfer outbound booking window is closed for this bank date"
        }
    }
}

/**
 * A key names one request. A stored transaction is handed back only to the request that created it,
 * so a caller never reads another movement's status as its own. Description and dates are not
 * compared: a retry may legitimately carry a later date.
 */
private fun Transaction.requireSameRequest(command: InitiateTransactionCommand): Transaction {
    val sameRequest = type == command.type &&
        sourceAccountId == command.sourceAccountId &&
        targetAccountId == command.targetAccountId &&
        initiatedByPartyId == command.initiatedByPartyId &&
        reversalOf == command.reversalOf &&
        amount.currency.code == command.currencyCode
    if (!sameRequest || !hasSameMoney(command)) {
        throw ResourceConflictException(
            "Idempotency key is bound to a different request",
            code = "IDEMPOTENCY_KEY_REUSED",
        )
    }
    return this
}

/**
 * A cross-currency request fixes one side. With a fixed settlement amount, that side is compared and
 * the payment amount is not: the caller reprices it from a live rate on every retry. Without one, the
 * payment amount is compared and the settlement amount, derived from a live rate here, is not.
 */
private fun Transaction.hasSameMoney(command: InitiateTransactionCommand): Boolean {
    val settlement = command.settlementCurrencyCode?.takeIf { it.isNotBlank() } ?: command.currencyCode
    if (baseAmount.currency.code != settlement) return false
    val fixed = command.settlementAmount?.takeIf { it.signum() > 0 && settlement != command.currencyCode }
    val (stored, requested) = if (fixed != null) baseAmount to fixed else amount to command.amount
    return stored.amount.compareTo(RoundingPolicy.LEDGER_POSTING.round(requested, stored.currency)) == 0
}

private fun InitiateTransactionCommand.syntheticBankDate(): LocalDate? =
    valueDate.takeIf { syntheticTransferDirection != null }

class TransactionNotFoundException(message: String) : RuntimeException(message)

/**
 * A transaction update raced a concurrent modification (#465): the caller's domain object was
 * read at a version the row no longer has — e.g. two reversals with distinct idempotency keys
 * both saw COMPLETED, and only the winner may flip it (each extra winner would initiate one
 * extra reversal credit). Dedicated type (not IllegalStateException — two competing mappers,
 * libs 422 vs service, non-deterministic per request; see issue #526) mapped to 409.
 */
class TransactionUpdateConflictException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
class FxRateUnavailableException(message: String) : RuntimeException(message)

private suspend fun TransactionService.refuseUncreditableTarget(command: InitiateTransactionCommand) {
    val target = command.targetAccountId ?: return
    accountBookings.requireTargetCreditable(target, command.synthetic)
}

private fun validateBranchRoute(
    command: InitiateTransactionCommand,
    source: com.openbank.libs.market.BookingContext?,
    target: com.openbank.libs.market.BookingContext?,
    amount: Money,
    base: Money,
) {
    if (listOfNotNull(source, target).none { it.mode == "BRANCH" }) return
    com.openbank.libs.market.BranchPaymentCurrency.of(amount.currency.code)
    check(command.sourceAccountId == null || command.sourceAccountId != command.targetAccountId) {
        "Branch payment requires distinct accounts"
    }
    check(command.sourceAccountId == null || source?.mode == "BRANCH") { "Source branch attribution is unknown" }
    check(command.targetAccountId == null || target?.mode == "BRANCH") { "Target branch attribution is unknown" }
    check(source == null || target == null || source.bankId == target.bankId) {
        "An internal transfer must stay in one bank"
    }
    check(amount.currency == base.currency) { "Branch FX payments require a separately verified FX route" }
}

private fun transactionIdOf(cursor: String): UUID = try {
    UUID.fromString(CursorEncoder.decode(cursor))
} catch (e: IllegalArgumentException) {
    throw IllegalArgumentException("Invalid transaction cursor", e)
}
