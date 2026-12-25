// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.it

import com.openbank.lending.application.port.out.BorrowerAccountLookupPort
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.libs.domain.money.Money
import io.smallrye.mutiny.Uni
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.time.LocalDate
import java.util.UUID

/**
 * Test-scope CDI alternatives for the disbursement's customer-credit leg (#3931), outranking the
 * production `@Default` no-op (which now correctly fails the disbursement — a build with no real
 * backend genuinely cannot pay a customer, and must say so rather than pretend to).
 *
 * [LendingOutboxWriteIT] boots the real app end-to-end to prove a `loan.disbursed` outbox row gets
 * written; the customer-credit integration is a different concern with its own coverage
 * (`LendingServiceTest`'s `disburse fails when...` tests) and must not be what makes THIS test
 * flaky or fail. Unconditionally succeeding — no `@IfBuildProperty` gate — because these are test
 * sources only, never packaged into the running service.
 */
@ApplicationScoped
@Alternative
@Priority(200)
class TestBorrowerAccountLookupPort : BorrowerAccountLookupPort {
    /** Parties whose account a test needs to know; everyone else gets a random one. */
    val known: MutableMap<UUID, UUID> = java.util.concurrent.ConcurrentHashMap()

    override fun findCurrentAccount(partyId: UUID, currency: String): Uni<UUID?> =
        Uni.createFrom().item(known[partyId] ?: UUID.randomUUID())
}

@ApplicationScoped
@Alternative
@Priority(200)
class TestBorrowerCreditPort : BorrowerCreditPort {
    /** Every reference this port was asked to move customer money for (LedgerBackfillIT asserts none). */
    val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    override fun credit(reference: String, borrowerAccountId: UUID, amount: Money): Uni<Unit> {
        calls += reference
        return Uni.createFrom().item(Unit)
    }
    override fun debit(reference: String, borrowerAccountId: UUID, amount: Money, description: String): Uni<Unit> {
        calls += reference
        return Uni.createFrom().item(Unit)
    }

    data class Debit(val reference: String, val account: UUID, val amount: Money, val valueDate: LocalDate)

    /** One per reference, like transaction-service; [debitAttempts] counts the calls. */
    val debits: MutableMap<String, Debit> = java.util.concurrent.ConcurrentHashMap()
    val debitAttempts: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Accounts without cover. */
    val refusing: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Accounts transaction-service does not know: the request is turned away and nothing is stored. */
    val rejecting: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Accounts whose payment workflow has not decided yet when the caller stops waiting: nothing is booked. */
    val undecided: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Accounts whose debit is booked but never answered. */
    val silent: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun debitOn(
        reference: String,
        borrowerAccountId: UUID,
        amount: Money,
        description: String,
        valueDate: LocalDate,
    ): Uni<BorrowerDebitOutcome> {
        calls += reference
        debitAttempts += reference
        if (borrowerAccountId in undecided) {
            return Uni.createFrom().failure(IllegalStateException("Borrower debit is not confirmed"))
        }
        if (borrowerAccountId in refusing) return Uni.createFrom().item(BorrowerDebitOutcome.REFUSED)
        if (borrowerAccountId in rejecting) return Uni.createFrom().item(BorrowerDebitOutcome.REJECTED)
        debits.putIfAbsent(reference, Debit(reference, borrowerAccountId, amount, valueDate))
        if (borrowerAccountId in silent) {
            return Uni.createFrom().failure(IllegalStateException("no answer from internal-host"))
        }
        return Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED)
    }
}

/**
 * Test-scope stand-in for [com.openbank.lending.application.port.out.LedgerPostingPort] (#6057).
 *
 * The production `@Default` [com.openbank.lending.infrastructure.adapter.NoOpLedgerPostingPort] now
 * REFUSES every posting instead of returning the real adapter's success value, so a `@QuarkusTest`
 * that drives a real disbursement needs an explicit stub rather than silently riding on a defect.
 * That is the point of the change: no build gets a "posted" answer from something that posts
 * nothing — a test has to say out loud that it is standing in for the ledger.
 *
 * Postings are recorded so a test can assert on what the flow tried to post.
 */
@ApplicationScoped
@Alternative
@Priority(200)
class TestRecordingLedgerPostingPort : com.openbank.lending.application.port.out.LedgerPostingPort {
    val recorded: MutableList<com.openbank.lending.application.port.out.LedgerPosting> =
        java.util.Collections.synchronizedList(mutableListOf())

    /**
     * The ledger's idempotency contract, emulated: one journal per reference, a repeated reference
     * is a no-op replay (ledger `ledger_idempotency`). LedgerBackfillIT counts journals here.
     */
    val journals: MutableMap<String, com.openbank.lending.application.port.out.LedgerPosting> =
        java.util.concurrent.ConcurrentHashMap()

    /**
     * The ledger's line invariant, emulated (#11487): ledger-service stores `journal_lines.amount` under
     * `CHECK (amount > 0)`. The postings are built into lines exactly as the real adapter does
     * ([com.openbank.lending.infrastructure.client.LendingJournalFactory]) and a non-positive line is
     * refused. Without this the stub accepted the backfill void's negated mirrors, which the real ledger
     * refused for all 44 loans on the sandbox.
     */
    private fun ledgerRefusal(posting: com.openbank.lending.application.port.out.LedgerPosting): Throwable? {
        val lines = com.openbank.lending.infrastructure.client.LendingJournalFactory.buildLines(
            posting,
            com.openbank.lending.infrastructure.client.LendingGlChart.accountsFor(posting.amount.currency.code),
        )
        return lines.firstOrNull { it.amount.signum() <= 0 }?.let {
            IllegalStateException(
                "ledger refuses ${posting.reference}: line amount ${it.amount} violates chk_journal_lines_amount",
            )
        }
    }

    /** References that fail exactly once — failure injection for the stop-and-re-run path. */
    val failOnce: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun post(posting: com.openbank.lending.application.port.out.LedgerPosting): Uni<Unit> {
        recorded += posting
        if (failOnce.remove(posting.reference)) {
            return Uni.createFrom().failure(IllegalStateException("injected ledger failure for ${posting.reference}"))
        }
        ledgerRefusal(posting)?.let { return Uni.createFrom().failure(it) }
        journals.putIfAbsent(posting.reference, posting)
        return Uni.createFrom().item(Unit)
    }

    private val prepared: MutableMap<String, com.openbank.lending.application.port.out.LedgerPosting> =
        java.util.concurrent.ConcurrentHashMap()

    override fun prepareAccrual(
        posting: com.openbank.lending.application.port.out.LedgerPosting,
    ): com.openbank.lending.application.port.out.PreparedAccrualPosting {
        prepared[posting.reference] = posting
        return com.openbank.lending.application.port.out.PreparedAccrualPosting(
            posting.reference,
            UUID.nameUUIDFromBytes(posting.reference.toByteArray()),
            checkNotNull(posting.accountingDate),
            "{}",
        )
    }

    /** Accounting days the ledger refuses for keys it does not hold yet, as in its enforce mode. */
    val closedDays: MutableSet<LocalDate> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun redateAccrual(
        posting: com.openbank.lending.application.port.out.PreparedAccrualPosting,
        accountingDate: LocalDate,
    ): com.openbank.lending.application.port.out.PreparedAccrualPosting = posting.copy(accountingDate = accountingDate)

    override fun postPreparedAccrual(
        posting: com.openbank.lending.application.port.out.PreparedAccrualPosting,
    ): Uni<com.openbank.lending.application.port.out.AccrualPostingReceipt> {
        recordTaint(posting.reference)
        return if (posting.accountingDate in closedDays && posting.reference !in journals) {
            Uni.createFrom().failure(
                com.openbank.lending.application.port.out.AccountingDayClosedException(IllegalStateException("409")),
            )
        } else {
            post(prepared.getValue(posting.reference)).map {
                com.openbank.lending.application.port.out.AccrualPostingReceipt(
                    UUID.nameUUIDFromBytes("${posting.reference}:journal".toByteArray()),
                    posting.transactionId,
                    posting.accountingDate,
                )
            }
        }
    }

    /** Emulates ledger-service's `Idempotent-Replayed` header: a repeated reference is REPLAYED (#10904). */
    override fun postReportingReplay(
        posting: com.openbank.lending.application.port.out.LedgerPosting,
    ): Uni<com.openbank.lending.application.port.out.LedgerPostResult> = postForReceipt(posting).map { it.result }

    /** Per reference, whether each attempt arrived as synthetic: what the real client would send as a header. */
    val taints: MutableMap<String, List<Boolean>> = java.util.concurrent.ConcurrentHashMap()

    private fun recordTaint(reference: String) {
        taints.merge(
            reference,
            listOf(com.openbank.libs.messaging.SyntheticTaintKafkaRail.currentlyTainted()),
        ) { earlier, now -> earlier + now }
    }

    /** As ledger-service: a replay answers with the amount of the first journal. */
    override fun postForReceipt(
        posting: com.openbank.lending.application.port.out.LedgerPosting,
    ): Uni<com.openbank.lending.application.port.out.LedgerReceipt> {
        recordTaint(posting.reference)
        recorded += posting
        if (failOnce.remove(posting.reference)) {
            return Uni.createFrom().failure(IllegalStateException("injected ledger failure for ${posting.reference}"))
        }
        ledgerRefusal(posting)?.let { return Uni.createFrom().failure(it) }
        val first = journals.putIfAbsent(posting.reference, posting) == null
        return Uni.createFrom().item(
            com.openbank.lending.application.port.out.LedgerReceipt(
                if (first) {
                    com.openbank.lending.application.port.out.LedgerPostResult.POSTED
                } else {
                    com.openbank.lending.application.port.out.LedgerPostResult.REPLAYED
                },
                journals.getValue(posting.reference).amount,
            ),
        )
    }
}
