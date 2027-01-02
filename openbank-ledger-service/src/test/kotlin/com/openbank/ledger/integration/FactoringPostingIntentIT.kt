// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.application.port.out.FactoringPostingIntent
import com.openbank.ledger.application.port.out.JournalRepository
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalLine
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.JournalStatus
import com.openbank.ledger.domain.model.LedgerConflictException
import com.openbank.libs.domain.money.Money
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.response.Response
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@TestProfile(FactoringPostingIntentIT.Profile::class)
@TestSecurity(user = FactoringPostingIntent.PRINCIPAL, roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-factoring"),
        Claim(key = "preferred_username", value = FactoringPostingIntent.PRINCIPAL),
        Claim(key = "sub", value = "factoring-posting-intent-fixture"),
    ],
)
class FactoringPostingIntentIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresTestResource::class.java,
                mapOf("db" to "ledger_factoring_it"),
            ),
            QuarkusTestProfile.TestResourceEntry(SyntheticTransferEvidenceIT.NoBrokerResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.synthetic.trusted-principals" to FactoringPostingIntent.PRINCIPAL,
            "openbank.ledger.factoring-bindings" to "CREDIT:$SELLER",
            "authz.enforce" to "false",
            "quarkus.otel.sdk.disabled" to "true",
        )
    }

    @Inject
    lateinit var db: DataSource

    @Inject
    lateinit var journals: JournalRepository

    @Test
    fun `malformed or unsupported operations cannot claim a journal through either route`() {
        val id = UUID.randomUUID()
        val invalid = listOf(
            "factoring:funding",
            "factoring:funding:",
            "factoring:funding: ",
            "factoring:funding:$id:extra",
            "factoring:other:$id",
            "factoring:collection:$id", // The funding fixture has both directions reversed for collection.
        )
        invalid.forEach { key ->
            assertEquals(422, post(key).statusCode, key)
            assertEquals(422, post(key, generic = true).statusCode, key)
            assertEquals(0, intentCount(key))
            assertEquals(0, journalCount(key))
        }
    }

    @Test
    fun `an outdated writer is told to retry and the same key then posts in the new shape`() {
        val key = newKey()
        listOf(false, true).forEach { generic ->
            val refused = post(key, generic = generic, depositAccount = null)
            assertEquals(503, refused.statusCode)
            assertEquals("30", refused.header("Retry-After"))
        }
        assertEquals(0, intentCount(key))
        assertEquals(0, journalCount(key))

        assertEquals(201, post(key).statusCode)
    }

    @Test
    fun `disabled retained payable rejects before reservation then both directions replay exactly once`() {
        val funding = newKey()
        val creditNote = "factoring:credit_note:${UUID.randomUUID()}"
        db.connection.use { connection ->
            connection.createStatement().use { sql ->
                // The isolated test chart starts with the proposed disabled liability.
                sql.executeUpdate(
                    "INSERT INTO gl_accounts (id,code,name,type,currency_code,is_leaf,is_enabled) " +
                        "VALUES ('$PAYABLE','2210','Retained purchase price','LIABILITY','CZK',true,false)",
                )
                assertEquals(422, post(funding, retained = true).statusCode)
                assertEquals(0, intentCount(funding))
                assertEquals(0, journalCount(funding))
                assertEquals(1, sql.executeUpdate("UPDATE gl_accounts SET is_enabled=true WHERE id='$PAYABLE'"))
                try {
                    val fundedId = assertConcurrentReplay(funding)
                    val correctedId = assertConcurrentReplay(creditNote)
                    assertCustomerEvents(fundedId, 1)
                    assertCustomerEvents(correctedId, 0)
                    val query = "SELECT count(*) FROM journal_lines " +
                        "WHERE gl_account_id=?::uuid AND sub_account_id IS NULL"
                    assertEquals(1, count("$query AND side='D'", PAYABLE))
                    assertEquals(1, count("$query AND side='C'", PAYABLE))
                } finally {
                    sql.executeUpdate("UPDATE gl_accounts SET is_enabled=false WHERE id='$PAYABLE'")
                }
            }
        }
    }

    private fun assertConcurrentReplay(key: String): String {
        val gate = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val replies = List(2) {
                executor.submit<Response> {
                    gate.await(10, TimeUnit.SECONDS)
                    post(key, retained = true)
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(listOf(201, 201), replies.map { it.statusCode })
            assertEquals(1, replies.map { it.jsonPath().getString("id") }.distinct().size)
            assertEquals(1, journalCount(key))
            assertEquals(1, intentCount(key))
            return replies.first().jsonPath().getString("id")
        } finally {
            executor.shutdownNow()
        }
    }

    private fun assertCustomerEvents(id: String, expected: Int) {
        val sql = "SELECT count(*) FROM ledger_outbox WHERE event_type='AccountBookedChanged' " +
            "AND payload::jsonb->>'journalEntryId' = ?"
        assertEquals(expected, count(sql, id))
    }

    @Test
    fun `concurrent exact posting claims one intent and one journal`() {
        val key = newKey()
        val gate = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val responses = List(2) {
                executor.submit<Response> {
                    gate.await(10, TimeUnit.SECONDS)
                    post(key)
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(listOf(201, 201), responses.map { it.statusCode })
            assertEquals(1, responses.map { it.jsonPath().getString("id") }.distinct().size)
            responses.forEach { assertFalse(it.jsonPath().getMap<String, Any>("$").containsKey("factoringPosting")) }
            assertNoMarkerInEvents(UUID.fromString(responses.first().jsonPath().getString("id")))
            assertEquals(1, intentCount(key))
            assertEquals(1, journalCount(key))
        } finally {
            executor.shutdownNow()
        }
        assertEquals(409, post(key, amount = "4.01").statusCode)
        assertEquals(409, post(key, date = "2026-09-02").statusCode)
        assertEquals(1, journalCount(key))
    }

    @Test
    fun `invalid money rate or journal facts do not reserve a poisoned key`() {
        fun refused(status: Int, attempt: (String) -> Response) {
            val key = newKey()
            assertEquals(status, attempt(key).statusCode)
            assertEquals(0, intentCount(key))
            assertEquals(0, journalCount(key))
            assertEquals(201, post(key).statusCode)
            assertEquals(1, intentCount(key))
            assertEquals(1, journalCount(key))
        }
        refused(400) { post(it, fxRate = "1.12345678901") }
        refused(400) { post(it, fxRate = "1E+1000000000") }
        refused(400) { post(it, amount = "1E+1000000000") }
        refused(400) { post(it, amount = "100000000000000.00") }
        refused(400) { post(it, currency = "czk") }
        refused(400) { post(it, description = "x".repeat(501)) }
        refused(422) { post(it, creditAmount = "3.99") }
        refused(422) { post(it, debitGl = UUID.randomUUID().toString()) }
        refused(422) { post(it, pairs = 251) }
    }

    @Test
    fun `malformed Unicode cannot reserve the key or description with replacement bytes`() {
        val base = newKey()
        val replacement = "$base?"
        assertThrows(IllegalArgumentException::class.java) {
            FactoringPostingIntent.from(intendedPosting(base + '\uD800'))
        }
        val replacementId = UUID.nameUUIDFromBytes(replacement.toByteArray(Charsets.UTF_8))
        // Send a literal JSON escape, not a malformed JVM String that an HTTP encoder may replace.
        assertEquals(400, postRaw("$base\\uD800", replacementId, "null").statusCode)
        assertEquals(0, intentCount(replacement))
        assertEquals(0, journalCount(replacement))
        assertEquals(201, post(replacement).statusCode)

        val key = newKey()
        assertThrows(IllegalArgumentException::class.java) {
            FactoringPostingIntent.from(intendedPosting(key).copy(description = "\uD800"))
        }
        val transaction = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        assertEquals(400, postRaw(key, transaction, "\"\\uD800\"").statusCode)
        assertEquals(0, intentCount(key))
        assertEquals(0, journalCount(key))
        assertEquals(201, post(key, description = "?").statusCode)
    }

    private fun postRaw(keyJson: String, transaction: UUID, descriptionJson: String): Response =
        given().contentType("application/json").header("x-openbank-synthetic", "true").body(
            """
            {
              "idempotencyKey": "$keyJson",
              "transactionId": "$transaction",
              "entryDate": "2026-09-01",
              "valueDate": "2026-09-01",
              "createdBy": "$ACTOR",
              "description": $descriptionJson,
              "lines": [
                {"glAccountId":"$RECEIVABLE","side":"DEBIT","amount":4.00,"currencyCode":"CZK",
                 "baseAmount":4.00,"baseCurrencyCode":"CZK"},
                {"glAccountId":"$DEPOSIT","side":"CREDIT","amount":4.00,"currencyCode":"CZK",
                 "baseAmount":4.00,"baseCurrencyCode":"CZK","subAccountId":"$SELLER"}
              ]
            }
            """.trimIndent(),
        ).post("/api/v1/journals/factoring")

    @Test
    fun `equivalent decimal rates and amounts replay after database storage`() {
        val key = newKey()
        val description = "x".repeat(FactoringPostingIntent.MAX_DESCRIPTION_LENGTH)
        val original = post(key, amount = "4.0", fxRate = "1.2", description = description)
        assertEquals(201, original.statusCode)
        val replay = post(key, amount = "4.00", fxRate = "1.2000000000", description = description)
        assertEquals(201, replay.statusCode)
        assertEquals(original.jsonPath().getString("id"), replay.jsonPath().getString("id"))
        assertEquals(1, intentCount(key))
        assertEquals(1, journalCount(key))
        // Unlike the dedicated route, generic posting still accepts lowercase instructed currency.
        val generic = newKey()
        assertEquals(201, post(generic, generic = true, currency = "czk").statusCode)
        assertEquals(0, intentCount(generic))
    }

    @Test
    fun `concurrent dedicated requests with different facts reserve only one winner`() {
        val key = newKey()
        val attempts = listOf("4.00" to "2026-09-01", "5.00" to "2026-09-02")
        val gate = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val responses = attempts.map { (amount, date) ->
                executor.submit<Response> {
                    gate.await(10, TimeUnit.SECONDS)
                    post(key, amount, date)
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(listOf(201, 409), responses.map { it.statusCode }.sorted())
            val winner = attempts[responses.indexOfFirst { it.statusCode == 201 }]
            val loser = attempts[responses.indexOfFirst { it.statusCode == 409 }]
            assertEquals(201, post(key, winner.first, winner.second).statusCode)
            assertEquals(409, post(key, loser.first, loser.second).statusCode)
            assertEquals(1, intentCount(key))
            assertEquals(1, journalCount(key))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `unfenced generic writer can win a journal while dedicated posting waits on its intent`() {
        val key = newKey()
        insertIntent(FactoringPostingIntent.from(intendedPosting(key)))
        val workers = Executors.newSingleThreadExecutor()
        try {
            val dedicated = withLockedIntent(key) { holderPid ->
                val pending = workers.submit<Response> { post(key) }
                waitForIntentLock(holderPid, pending)
                val generic = post(key, amount = "5.00", generic = true)
                assertEquals(201, generic.statusCode)
                assertEquals(1, journalCount(key))
                check(!pending.isDone) { "Dedicated request finished before releasing the held intent" }
                check(hasIntentWaiter(holderPid)) { "Dedicated request no longer waits on the held intent" }
                pending
            }
            // A 409 here does not mean no money has moved: the old writer already committed.
            assertEquals(409, dedicated.get(30, TimeUnit.SECONDS).statusCode)
            assertEquals(409, post(key).statusCode)
            assertEquals(1, intentCount(key))
            assertEquals(1, journalCount(key))
        } finally {
            workers.shutdownNow()
        }
    }

    private fun intendedPosting(key: String): PostJournalCommand {
        val transaction = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        val date = LocalDate.of(2026, 9, 1)
        val amount = BigDecimal("4.00")
        return PostJournalCommand(
            idempotencyKey = key,
            transactionId = transaction,
            entryDate = date,
            valueDate = date,
            description = null,
            lines = listOf(
                JournalLineRequest(
                    UUID.fromString(RECEIVABLE),
                    JournalSide.DEBIT,
                    amount,
                    "CZK",
                    null,
                    amount,
                    "CZK",
                ),
                JournalLineRequest(
                    UUID.fromString(DEPOSIT),
                    JournalSide.CREDIT,
                    amount,
                    "CZK",
                    null,
                    amount,
                    "CZK",
                    UUID.fromString(SELLER),
                ),
            ),
            postedBy = UUID.fromString(ACTOR),
            synthetic = true,
            origin = FactoringPostingIntent.origin(transaction),
            factoringPosting = true,
        )
    }

    /** Keep the existing intent row locked until the unfenced generic writer commits. */
    private fun <T> withLockedIntent(key: String, block: (Int) -> T): T = db.connection.use { holder ->
        holder.autoCommit = false
        try {
            lockIntent(holder, key)
            val result = block(backendPid(holder))
            holder.commit()
            result
        } finally {
            holder.rollback()
        }
    }

    private fun lockIntent(connection: Connection, key: String) {
        connection.prepareStatement(
            "SELECT idempotency_key FROM ledger_factoring_posting_intents WHERE idempotency_key = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows -> check(rows.next()) }
        }
    }

    private fun backendPid(connection: Connection): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }

    private fun waitForIntentLock(holderPid: Int, pending: Future<Response>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!hasIntentWaiter(holderPid)) {
            check(!pending.isDone) {
                "Dedicated request completed before taking the intent lock: HTTP ${pending.get().statusCode}"
            }
            check(System.nanoTime() < deadline) {
                "Dedicated request never waited on the held intent (backend $holderPid)"
            }
            Thread.sleep(100)
        }
    }

    private fun hasIntentWaiter(holderPid: Int): Boolean = db.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() " +
                "AND wait_event_type='Lock' AND query LIKE '%ledger_factoring_posting_intents%' " +
                "AND ? = ANY(pg_blocking_pids(pid))",
        ).use { statement ->
            statement.setInt(1, holderPid)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1) > 0
            }
        }
    }

    @Test
    fun `historical journal is adopted only on an exact replay of verified facts`() {
        val key = newKey()
        // The generic route still has its original replay contract and no intent fence.
        val journal = post(key, generic = true)
        assertEquals(201, journal.statusCode)
        assertEquals(0, intentCount(key))
        val oldReplay = post(key, amount = "4.01", generic = true)
        assertEquals(201, oldReplay.statusCode)
        assertEquals(journal.jsonPath().getString("id"), oldReplay.jsonPath().getString("id"))
        assertEquals(0, intentCount(key))
        assertEquals(409, post(key, amount = "4.01").statusCode)
        assertEquals(0, intentCount(key))
        val replay = post(key)
        assertEquals(201, replay.statusCode)
        assertEquals(journal.jsonPath().getString("id"), replay.jsonPath().getString("id"))
        assertEquals(1, intentCount(key))
        assertEquals(1, journalCount(key))
    }

    @Test
    fun `repository fence refuses direct factoring journal writes without an intent`() {
        val key = newKey()
        val transaction = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        val journal = UUID.randomUUID()
        val date = LocalDate.of(2026, 9, 1)
        val amount = Money.of(BigDecimal("4.00"), "CZK")
        val entry = JournalEntry(
            id = journal,
            entryNumber = 987654321L,
            transactionId = transaction,
            entryDate = date,
            valueDate = date,
            description = "Fence test",
            status = JournalStatus.POSTED,
            lines = listOf(
                JournalLine(
                    UUID.randomUUID(),
                    journal,
                    UUID.fromString("a0000000-0000-0000-0000-000000001200"),
                    JournalSide.DEBIT,
                    amount,
                    null,
                    amount,
                    1,
                ),
                JournalLine(
                    UUID.randomUUID(), journal, UUID.fromString("a0000000-0000-0000-0000-000000000002"),
                    JournalSide.CREDIT, amount, null, amount, 2, UUID.fromString(SELLER),
                ),
            ),
            createdAt = Instant.now(),
            createdBy = UUID.randomUUID(),
            version = 0,
            synthetic = true,
            origin = FactoringPostingIntent.origin(transaction),
            factoringPosting = true,
        )
        fun assertFenced() {
            assertThrows(LedgerConflictException::class.java) {
                VertxContextSupport.subscribeAndAwait {
                    uni(CoroutineScope(Dispatchers.Unconfined)) {
                        journals.save(entry, key, emptyList())
                        Unit
                    }
                }
            }
            assertEquals(0, journalCount(key))
        }
        assertFenced()
        val intent = FactoringPostingIntent.from(key, entry)
        insertIntent(intent.copy(postingDate = date.plusDays(1)))
        assertFenced()
    }

    private fun insertIntent(intent: FactoringPostingIntent) {
        db.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO ledger_factoring_posting_intents " +
                    "(idempotency_key, transaction_id, fingerprint, posting_date) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, intent.key)
                statement.setObject(2, intent.transactionId)
                statement.setString(3, intent.fingerprint)
                statement.setObject(4, intent.postingDate)
                statement.executeUpdate()
            }
        }
    }

    private fun post(
        key: String,
        amount: String = "4.00",
        date: String = "2026-09-01",
        generic: Boolean = false,
        currency: String = "CZK",
        fxRate: String? = null,
        creditAmount: String = amount,
        debitGl: String = RECEIVABLE,
        pairs: Int = 1,
        description: String? = null,
        retained: Boolean = false,
        depositAccount: String? = SELLER,
    ): Response {
        val transaction = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        fun line(gl: String, side: String, value: String, account: String? = null) = mapOf(
            "glAccountId" to gl,
            "side" to side,
            "amount" to value,
            "currencyCode" to currency,
            "fxRate" to fxRate,
            "baseAmount" to value,
            "baseCurrencyCode" to "CZK",
            "subAccountId" to account,
        )
        return given().contentType("application/json").header("x-openbank-synthetic", "true").body(
            mapOf(
                "idempotencyKey" to key,
                "transactionId" to transaction,
                "entryDate" to date,
                "valueDate" to date,
                "createdBy" to ACTOR,
                "description" to description,
                "origin" to mapOf("kind" to "OTHER", "sourceRecordId" to transaction),
                "lines" to when {
                    !retained -> List(pairs) {
                        listOf(line(debitGl, "DEBIT", amount), line(DEPOSIT, "CREDIT", creditAmount, depositAccount))
                    }.flatten()
                    key.startsWith("factoring:credit_note:") ->
                        listOf(line(PAYABLE, "DEBIT", "1.00"), line(RECEIVABLE, "CREDIT", "1.00"))
                    else -> listOf(
                        line(RECEIVABLE, "DEBIT", "4.00"),
                        line(DEPOSIT, "CREDIT", "2.00", SELLER),
                        line(FEE, "CREDIT", "1.00"),
                        line(PAYABLE, "CREDIT", "1.00"),
                    )
                },
            ),
        ).post(if (generic) "/api/v1/journals" else "/api/v1/journals/factoring")
    }

    private fun assertNoMarkerInEvents(journalId: UUID) {
        db.connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*), count(*) FILTER (WHERE jsonb_exists(payload::jsonb, 'factoringPosting')) " +
                    "FROM ledger_outbox WHERE (event_type = 'JournalPosted' AND aggregate_id = ?) " +
                    "OR (event_type = 'AccountBookedChanged' AND payload::jsonb->>'journalEntryId' = ?)",
            ).use { statement ->
                statement.setObject(1, journalId)
                statement.setString(2, journalId.toString())
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    assertEquals(2, rows.getInt(1))
                    assertEquals(0, rows.getInt(2))
                }
            }
        }
    }

    private fun intentCount(key: String) =
        count("SELECT count(*) FROM ledger_factoring_posting_intents WHERE idempotency_key = ?", key)
    private fun journalCount(key: String) = count(
        "SELECT count(*) FROM journal_entries WHERE transaction_id = CAST(? AS uuid)",
        UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8)).toString(),
    )

    private fun count(sql: String, key: String): Int = db.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    private fun newKey() = "factoring:funding:${UUID.randomUUID()}"

    private companion object {
        const val PAYABLE = "a0000000-0000-0000-0000-000000002210"
        const val FEE = "a0000000-0000-0000-0000-000000004003"
        const val SELLER = "77777777-7777-7777-7777-777777777777"
        const val RECEIVABLE = "a0000000-0000-0000-0000-000000001200"
        const val DEPOSIT = "a0000000-0000-0000-0000-000000000002"
        const val ACTOR = "00000000-0000-0000-0000-0000000000fa"
    }
}
