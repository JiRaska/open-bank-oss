// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.refundablePayment
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    fun refund(disputeId: UUID): StoredRefund? = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT status, refusal_reason, refund_transaction_id FROM dispute_refunds WHERE dispute_id = ?",
        ).use { query ->
            query.setObject(1, disputeId)
            query.executeQuery().use {
                if (it.next()) {
                    StoredRefund(it.getString(1), it.getString(2), it.getObject(3, UUID::class.java))
                } else {
                    null
                }
            }
        }
    }

    /** Transactions that give this payment back, whoever created them. */
    fun returnsOf(payment: UUID): Int = count("SELECT count(*) FROM transactions WHERE reversal_of = ?", payment)

    fun outcomes(disputeId: UUID): Int = count(
        "SELECT count(*) FROM transaction_outbox WHERE aggregate_id = ? " +
            "AND event_type = 'openbank.transactions.dispute-refund.outcome'",
        disputeId,
    )

    fun ledgerPostings(refundTransactionId: UUID): Int = LedgerWireMockResource.server.findAll(
        postRequestedFor(urlEqualTo(LedgerWireMockResource.JOURNALS_PATH))
            .withRequestBody(matchingJsonPath("$.transactionId", equalTo(refundTransactionId.toString()))),
    ).size

    fun closeAccount(id: UUID) {
        LedgerWireMockResource.server.stubFor(
            get(urlEqualTo("/api/v1/accounts/$id")).willReturn(
                okJson("""{"id":"$id","bookingContext":null,"standing":{"mayCredit":false}}"""),
            ),
        )
    }

    fun <T> onVertx(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private fun count(sql: String, id: UUID): Int = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { query ->
            query.setObject(1, id)
            query.executeQuery().use {
                it.next()
                it.getInt(1)
            }
        }
    }
}
