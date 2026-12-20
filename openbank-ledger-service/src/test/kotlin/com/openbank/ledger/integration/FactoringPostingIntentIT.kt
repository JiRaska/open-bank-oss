// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.integration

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
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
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
                    uni(CoroutineScope(Dispatchers.Unconfined)) { journals.save(entry, key, emptyList()) }
                }
            }
            assertEquals(0, journalCount(key))
        }
        assertFenced()
        val intent = FactoringPostingIntent.from(key, entry)
        db.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO ledger_factoring_posting_intents " +
                    "(idempotency_key, transaction_id, fingerprint, posting_date) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, key)
                statement.setObject(2, transaction)
                statement.setString(3, intent.fingerprint)
                statement.setObject(4, date.plusDays(1))
                statement.executeUpdate()
            }
        }
        assertFenced()
    }

    private fun post(
        key: String,
        amount: String = "4.00",
        date: String = "2026-09-01",
        generic: Boolean = false,
    ): Response {
        val transaction = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
        fun line(gl: String, side: String, account: String? = null) = mapOf(
            "glAccountId" to gl,
            "side" to side,
            "amount" to amount,
            "currencyCode" to "CZK",
            "baseAmount" to amount,
            "baseCurrencyCode" to "CZK",
            "subAccountId" to account,
        )
        return given().contentType("application/json").header("x-openbank-synthetic", "true").body(
            mapOf(
                "idempotencyKey" to key,
                "transactionId" to transaction,
                "entryDate" to date,
                "valueDate" to date,
                "createdBy" to "00000000-0000-0000-0000-0000000000fa",
                "origin" to mapOf("kind" to "OTHER", "sourceRecordId" to transaction),
                "lines" to listOf(
                    line("a0000000-0000-0000-0000-000000001200", "DEBIT"),
                    line("a0000000-0000-0000-0000-000000000002", "CREDIT", SELLER),
                ),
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
        const val SELLER = "77777777-7777-7777-7777-777777777777"
    }
}
