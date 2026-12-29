// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.contract

import io.restassured.RestAssured.given
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * Provider-state seeding shared by the git-pact and broker verification classes (keep the two in sync).
 *
 * mcp-service's transaction-list pact used to replay against an EMPTY page, so its element shape -
 * including the `currency` field the provider has never sent (it sends `currencyCode`) - was never
 * compared with anything (#13225). Seeding one real transaction for a dedicated account makes the
 * replay check the element. Through the real REST route, with the verification class's own test
 * identity, so the row is exactly what a booking produces; the fixed idempotency key makes a repeated
 * state call replay the same transaction instead of adding a second one.
 */
object PactTransactionSeed {
    const val SEEDED_STATE = "transaction-service holds a transaction for the pact account"

    /** mcp-service's `TransactionListPactConsumerTest.PACT_SEEDED_ACCOUNT_ID`. */
    const val SEEDED_ACCOUNT_ID = "e2e2e2e2-f3f3-4b4b-8c8c-d0d0d0d0d0d0"

    /** billing-service's `BillingRecordOnlyPactConsumerTest`: the fee it records and the pocket it debits. */
    const val BILLING_TRANSACTION_ID = "12300000-0000-0000-0000-000000000001"
    const val BILLING_ACCOUNT_ID = "12300000-0000-0000-0000-000000000003"

    /**
     * Deployed and main consumer versions share these keys but not their request bodies.
     * An existing row correctly wins an idempotent replay, so every provider state must own
     * fresh synthetic data. Never change runtime idempotency or rewrite a consumer request.
     */
    fun resetInitiationState(dataSource: DataSource) = inIsolatedDatabase(dataSource) { connection ->
        val registryExists = hasTable(connection, "transaction_idempotency_keys")
        // Fixed key AND synthetic source account; never a caller-supplied identifier.
        listOf(
            "pact-domestic-txn-001" to "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
            "pact-sepa-txn-001" to "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
        ).forEach { (key, account) ->
            resetInitiationKey(connection, key, UUID.fromString(account), registryExists)
        }
    }

    /**
     * Removes billing's one recorded pact fee, so each replay really records it and answers 201.
     * The git-pact and the broker class replay the same fixed transaction id against one database;
     * without this the second replay is a correct idempotent 200 and the broker stores a false failure.
     */
    fun resetBillingRecordOnly(dataSource: DataSource) = inIsolatedDatabase(dataSource) { connection ->
        // An old deployed P can predate V26, which added record-only rows: nothing to remove there.
        if (!hasTable(connection, "record_only_transaction_ids")) return@inIsolatedDatabase
        val owned = "t.id = ? and t.source_account_id = ? and t.record_only_producer = 'BILLING'"
        listOf(
            "delete from transaction_outbox o using transactions t where o.aggregate_id = t.id and $owned",
            "delete from transaction_idempotency_keys r using transactions t " +
                "where r.idempotency_key = t.idempotency_key and r.transaction_id = t.id " +
                "and r.booking_date = t.booking_date and $owned",
            "delete from record_only_transaction_ids c using transactions t " +
                "where c.transaction_id = t.id and c.booking_date = t.booking_date and $owned",
            "delete from transactions t where $owned",
        ).forEach { sql ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, UUID.fromString(BILLING_TRANSACTION_ID))
                statement.setObject(2, UUID.fromString(BILLING_ACCOUNT_ID))
                statement.executeUpdate()
            }
        }
    }

    private fun inIsolatedDatabase(dataSource: DataSource, reset: (Connection) -> Unit) {
        dataSource.connection.use { connection ->
            check(connection.catalog == "openbank_transactions_it") {
                "Pact state reset requires the isolated transaction Testcontainers database"
            }
            connection.autoCommit = false
            try {
                reset(connection)
                connection.commit()
            } catch (error: Exception) {
                connection.rollback()
                throw error
            }
        }
    }

    private fun hasTable(connection: Connection, table: String): Boolean =
        connection.prepareStatement("select to_regclass(?) is not null").use { statement ->
            statement.setString(1, table)
            statement.executeQuery().use { rows ->
                rows.next()
                rows.getBoolean(1)
            }
        }

    private fun resetInitiationKey(connection: Connection, key: String, account: UUID, registryExists: Boolean) {
        val predicates = "t.idempotency_key = ? and t.source_account_id = ?"
        val deletes = mutableListOf(
            "delete from transaction_outbox o using transactions t " +
                "where o.aggregate_id = t.id and $predicates",
        )
        // Old deployed P predates V22. On current P remove only claims pointing
        // at this exact synthetic row; unrelated/retained claims remain intact.
        if (registryExists) {
            deletes += "delete from transaction_idempotency_keys r using transactions t " +
                "where r.idempotency_key = t.idempotency_key and r.transaction_id = t.id " +
                "and r.booking_date = t.booking_date and $predicates"
        }
        deletes += "delete from transactions t where $predicates"
        deletes.forEach { sql ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, key)
                statement.setObject(2, account)
                statement.executeUpdate()
            }
        }
    }

    fun seed(port: Int) {
        given()
            .baseUri("http://localhost:$port")
            .contentType("application/json")
            .body(
                """
                {
                  "idempotencyKey": "pact-mcp-list-seed",
                  "type": "DEBIT",
                  "sourceAccountId": "$SEEDED_ACCOUNT_ID",
                  "amount": 42.00,
                  "currencyCode": "CZK",
                  "description": "pact seed for the MCP transaction list",
                  "valueDate": "2026-01-20",
                  "rail": "INTERNAL",
                  "instructionType": "ONE_OFF"
                }
                """.trimIndent(),
            )
            .post("/api/v1/transactions")
            .then()
            .statusCode(201)
    }
}
