// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.refundablePayment
import io.quarkus.scheduler.kotlin.runtime.VertxDispatcher
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import io.vertx.core.Vertx
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

data class StoredRefund(val status: String, val reason: String?, val refundTransactionId: UUID?)

/** What the refund tests share: a completed payment, and the rows and ledger calls it leads to. */
@ApplicationScoped
class DisputeRefundFixture(private val transactions: TransactionRepository, private val dataSource: DataSource) {

    fun completedPayment(change: (Transaction) -> Transaction = { it }): Transaction {
        val payment = change(refundablePayment())
        val event = OutboxMessage(aggregateId = payment.id, eventType = "test.seeded", payload = "{}")
        return onVertx { transactions.save(payment, event) }
    }

    fun transaction(id: UUID): Transaction = checkNotNull(onVertx { transactions.findById(id) })

    fun refund(disputeId: UUID): StoredRefund? = query(REFUND, disputeId) {
        if (it.next()) StoredRefund(it.getString(1), it.getString(2), it.getObject(3, UUID::class.java)) else null
    }

    /** Transactions that give this payment back, whoever created them. */
    fun returnsOf(payment: UUID): Int = count("SELECT count(*) FROM transactions WHERE reversal_of = ?", payment)

    fun outcomes(disputeId: UUID): Int = count(
        "SELECT count(*) FROM transaction_outbox WHERE aggregate_id = ? " +
            "AND event_type = 'openbank.transactions.dispute-refund.outcome'",
        disputeId,
    )

    /** "attempt outcome reason" of every reported outcome. */
    fun answers(disputeId: UUID): List<String> = query(ANSWERS, disputeId) { rows ->
        generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
    }

    fun ledgerPostings(refundTransactionId: UUID): Int = LedgerWireMockResource.server.findAll(
        postRequestedFor(urlEqualTo(LedgerWireMockResource.JOURNALS_PATH))
            .withRequestBody(matchingJsonPath("$.transactionId", equalTo(refundTransactionId.toString()))),
    ).size

    fun closeAccount(id: UUID) = account(id, owner = id, mayCredit = false)

    /** By default every account belongs to somebody else. */
    fun account(id: UUID, owner: UUID, mayCredit: Boolean = true) {
        LedgerWireMockResource.server.stubFor(
            get(urlEqualTo("/api/v1/accounts/$id")).willReturn(
                okJson(
                    """{"id":"$id","partyId":"$owner","bookingContext":null,"standing":{"mayCredit":$mayCredit}}""",
                ),
            ),
        )
    }

    /** The ledger refuses this refund for good and says whether it holds a journal for it. */
    fun ledgerRefuses(refundTransactionId: UUID, journal: UUID?) {
        LedgerWireMockResource.server.stubFor(
            post(urlEqualTo(LedgerWireMockResource.JOURNALS_PATH))
                .withRequestBody(matchingJsonPath("$.transactionId", equalTo(refundTransactionId.toString())))
                .willReturn(okJson("""{"error":"closed"}""").withStatus(CONFLICT)),
        )
        val held = journal?.let { """{"id":"$it","transactionId":"$refundTransactionId","status":"POSTED"}""" }
        LedgerWireMockResource.server.stubFor(
            get(urlEqualTo("${LedgerWireMockResource.JOURNALS_PATH}/transaction/$refundTransactionId"))
                .willReturn(okJson("[${held.orEmpty()}]")),
        )
    }

    /** Runs [block] as the schedule runs its job: the same dispatcher returns every step to the Vert.x context. */
    fun <T> onVertx(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(VertxDispatcher(checkNotNull(Vertx.currentContext())))) { block() }
    }

    /** Where a dispute stands, for the message of a test that waited in vain. */
    fun trace(disputeId: UUID): String = "refund=${refund(disputeId)} outbox=" + query(OUTBOX, disputeId) { rows ->
        generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
    }

    private fun count(sql: String, id: UUID): Int = query(sql, id) {
        it.next()
        it.getInt(1)
    }

    private fun <T> query(sql: String, id: UUID, read: (ResultSet) -> T): T = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { query ->
            query.setObject(1, id)
            query.executeQuery().use(read)
        }
    }

    private companion object {
        const val CONFLICT = 409
        const val ANSWERS =
            "SELECT concat_ws(' ', payload::jsonb ->> 'refundAttempt', payload::jsonb ->> 'outcome', " +
                "payload::jsonb ->> 'reason') FROM transaction_outbox WHERE aggregate_id = ? " +
                "AND event_type = 'openbank.transactions.dispute-refund.outcome' ORDER BY 1"
        const val OUTBOX =
            "SELECT concat_ws(' ', event_type, status, attempt_count, last_error) FROM transaction_outbox " +
                "WHERE aggregate_id = ?"
        const val REFUND =
            "SELECT status, refusal_reason, refund_transaction_id FROM dispute_refunds WHERE dispute_id = ?"
    }
}
