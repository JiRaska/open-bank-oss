// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.FactoringConflictException
import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.application.workflow.FactoringAccountingActivities
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.libs.observability.DomainMetrics
import io.quarkus.scheduler.Scheduled
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.util.UUID

@ApplicationScoped
class FactoringAccountingState @Inject constructor(
    private val store: FactoringStore,
    private val service: FactoringService,
) {
    @Transactional
    fun dispatchPending(backoff: SignalBackoff, signal: (AccountingOperation) -> Unit) {
        if (!store.tryLockAccountingDispatch()) return
        backoff.due(store.pendingAccounting()).take(MAX_BATCH_SIZE).forEach(signal)
    }

    @Transactional
    fun operation(id: String) = requireNotNull(store.accounting(id)) { "Accounting operation not found" }

    @Transactional
    fun receivable(id: String) = store.receivable(id)

    @Transactional
    fun facility(id: String) = store.facility(id)

    fun posted(id: String, journalId: String, transactionId: String) =
        service.journalPosted(id, journalId, transactionId)

    fun complete(operation: AccountingOperation, journalId: String, recordOnlyId: String?) =
        service.completeAccounting(operation.id, journalId, recordOnlyId)

    fun failed(id: String, reason: String) = service.failAccounting(id, reason)

    @Transactional
    fun requireReserveOnPayable(receivableId: String) =
        service.requireReserveOnPayable(requireNotNull(store.receivable(receivableId)))

    private companion object {
        const val MAX_BATCH_SIZE = 20
    }
}

/** Temporal activities own remote calls; each retry uses the same durable operation and journal request. */
@ApplicationScoped
class FactoringAccountingActivitiesImpl @Inject constructor(
    private val state: FactoringAccountingState,
    @RestClient private val ledger: FactoringLedgerClient,
    @RestClient private val transactions: FactoringRecordOnlyClient,
    private val config: FactoringAccountingConfiguration,
) : FactoringAccountingActivities {
    override fun postJournal(operationId: String): String {
        val operation = state.operation(operationId)
        requireRecoverable(operation)
        operation.journalId?.let { return it }
        try {
            // Also covers operations queued before the upgrade and the automatic reserve release.
            // Only the posting is refused: an already posted journal still gets its customer record.
            if (operation.kind in DEBITS_RESERVE) state.requireReserveOnPayable(operation.receivableId)
            val request = journal(operation)
            val response = ledger.postJournal(request).ifNoItem().after(TIMEOUT).fail().await().indefinitely()
            require(response.status == "POSTED" && response.transactionId == UUID.fromString(operation.transactionId)) {
                "Ledger response does not prove this posting"
            }
            val posted = state.posted(operation.id, response.id.toString(), response.transactionId.toString())
            requireRecoverable(posted)
            return response.id.toString()
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            throw refusalOrRetry(operation, error, "LEDGER")
        }
    }

    override fun recordJournal(operationId: String, journalId: String): String {
        val operation = state.operation(operationId)
        requireRecoverable(operation)
        if (operation.journalId != journalId || journalId.isBlank()) {
            throw ApplicationFailure.newNonRetryableFailure(
                "Accounting operation has no matching posted journal",
                REFUSAL_TYPE,
            )
        }
        if (operation.status == AccountingStatus.RECORDED) {
            return requireNotNull(state.receivable(operation.receivableId)).status.name
        }
        try {
            state.complete(operation, journalId, recordCustomerSide(operation, journalId))
            return requireNotNull(state.receivable(operation.receivableId)).status.name
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            throw refusalOrRetry(operation, error, "TRANSACTION")
        }
    }

    /** A stale signal must not bypass the explicit operator transition out of FAILED. */
    private fun requireRecoverable(operation: AccountingOperation) {
        if (operation.status == AccountingStatus.FAILED) {
            throw ApplicationFailure.newNonRetryableFailure(
                "Accounting operation is stopped for reconciliation",
                REFUSAL_TYPE,
            )
        }
    }

    private fun refusalOrRetry(operation: AccountingOperation, error: Exception, party: String): Exception {
        if (!deterministic(error)) return error
        state.failed(operation.id, refusalReason(error, party))
        return ApplicationFailure.newNonRetryableFailure(error.message, REFUSAL_TYPE)
    }

    private fun journal(operation: AccountingOperation): FactoringJournalRequest {
        val receivable = requireNotNull(state.receivable(operation.receivableId))
        val facility = requireNotNull(state.facility(receivable.facilityId))
        return try {
            FactoringJournalFactory.journal(operation, receivable, facility, config.ledger())
        } catch (e: IllegalArgumentException) {
            throw FactoringConflictException(e.message ?: "The journal cannot be built", e)
        }
    }

    /** Records the journal's customer account line; a journal without one has nothing to show a customer. */
    private fun recordCustomerSide(operation: AccountingOperation, journalId: String): String? {
        val customerLine = journal(operation).lines.singleOrNull { it.subAccountId != null } ?: return null
        val request = RecordOnlyRequest(
            transactionId = UUID.fromString(operation.transactionId),
            journalId = UUID.fromString(journalId),
            accountId = requireNotNull(customerLine.subAccountId),
            side = customerLine.side,
            amount = customerLine.amount,
            currencyCode = customerLine.currencyCode,
            type = customerLine.side,
            description = "Factoring ${operation.kind.name.lowercase().replace('_', ' ')} ${operation.aggregateId}",
        )
        val recorded = transactions.record(request).ifNoItem().after(TIMEOUT).fail().await().indefinitely()
        require(
            recorded.status == "COMPLETED" &&
                recorded.journalId == request.journalId &&
                recorded.id == request.transactionId,
        ) {
            "Record-only response does not prove the projection"
        }
        return recorded.id.toString()
    }

    private companion object {
        const val REFUSAL_TYPE = "FactoringAccountingRefused"
        val DEBITS_RESERVE =
            setOf(AccountingKind.CREDIT_NOTE, AccountingKind.RECOURSE, AccountingKind.RESERVE_RELEASE)
        const val HTTP_CLIENT_ERROR_MIN = 400
        const val HTTP_CLIENT_ERROR_MAX = 499
        const val HTTP_REQUEST_TIMEOUT = 408
        const val HTTP_TOO_MANY_REQUESTS = 429
        val TIMEOUT: Duration = Duration.ofSeconds(3)
        fun deterministic(error: Throwable): Boolean {
            // A final answer stops automation for reconciliation. It cannot prove a prior
            // timed-out attempt did not commit, even if the operation has no journalId yet.
            if (error is FactoringConflictException) return true
            val status = (error as? WebApplicationException)?.response?.status ?: return false
            return status in HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX &&
                status != HTTP_REQUEST_TIMEOUT &&
                status != HTTP_TOO_MANY_REQUESTS
        }
    }
}

/** Database recovery closes the commit-to-signal gap; this worker never calls external accounting. */
@ApplicationScoped
class FactoringAccountingWorker @Inject constructor(
    private val state: FactoringAccountingState,
    private val workflow: FactoringWorkflowPort,
    private val config: FactoringAccountingConfiguration,
    metrics: DomainMetrics,
    clock: Clock,
) {
    private val backoff = SignalBackoff(clock)
    private val liveness = metrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)

    @Scheduled(
        identity = WORKFLOW_NAME,
        every = "{openbank.factoring.accounting.interval:2s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun run() {
        if (!config.enabled()) return
        var succeeded = 0
        var failed = 0
        withContext(Dispatchers.IO) {
            state.dispatchPending(backoff) { operation ->
                try {
                    workflow.accountingRequested(operation.receivableId, operation.id)
                    succeeded++
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    failed++
                    LOG.warnf(e, "Temporal recovery signal for %s remains retryable", operation.id)
                }
                // Back off failed attempts as well; otherwise the oldest 20 failures monopolise the batch.
                backoff.attempted(operation.id)
            }
        }
        liveness.recordRun(succeeded, if (failed == 0) emptyMap() else mapOf("temporal_signal" to failed))
    }

    private companion object {
        const val WORKFLOW_NAME = "factoring-accounting-dispatch"
        val EXPECTED_INTERVAL: Duration = Duration.ofSeconds(2)
        val LOG: Logger = Logger.getLogger(FactoringAccountingWorker::class.java)
    }
}

@ApplicationScoped
class FactoringAccountingConfiguration @Inject constructor(
    @ConfigProperty(name = "openbank.factoring.accounting.enabled", defaultValue = "false") val enabled: Boolean,
    @ConfigProperty(name = "openbank.factoring.ledger.receivable", defaultValue = ZERO_UUID) val receivable: String,
    @ConfigProperty(name = "openbank.factoring.ledger.fee-income", defaultValue = ZERO_UUID) val feeIncome: String,
    @ConfigProperty(name = "openbank.factoring.ledger.deposit-control", defaultValue = ZERO_UUID) val depositControl:
    String,
    @ConfigProperty(name = "openbank.factoring.ledger.reserve-payable", defaultValue = ZERO_UUID) val reservePayable:
    String,
    @ConfigProperty(name = "openbank.factoring.ledger.seller-account", defaultValue = ZERO_UUID) val sellerAccount:
    String,
    @ConfigProperty(name = "openbank.factoring.ledger.debtor-account", defaultValue = ZERO_UUID) val debtorAccount:
    String,
    @ConfigProperty(name = "openbank.factoring.ledger.system-actor", defaultValue = ZERO_UUID) val systemActor: String,
) {
    fun enabled() = enabled
    fun ledger() = FactoringLedgerConfig(
        UUID.fromString(receivable),
        UUID.fromString(feeIncome),
        UUID.fromString(depositControl),
        UUID.fromString(reservePayable),
        UUID.fromString(sellerAccount),
        UUID.fromString(debtorAccount),
        UUID.fromString(systemActor),
    )

    companion object {
        const val ZERO_UUID = "00000000-0000-0000-0000-000000000000"
    }
}
