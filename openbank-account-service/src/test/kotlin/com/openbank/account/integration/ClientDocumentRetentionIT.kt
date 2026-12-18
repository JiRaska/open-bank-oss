// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.infrastructure.persistence.repository.AccountOutboxRepositoryImpl
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.quarkus.redis.datasource.keys.RedisValueType
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.SoftAssertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource

/**
 * The real outbox, except that writing an event of a chosen document fails. A Mockito spy cannot do
 * this here: the backlog gauge calls the same bean from its own thread, and a call landing between
 * `doReturn` and `when` takes the stub, so the forced failure silently never happens.
 */
@Alternative
@ApplicationScoped
class FailableOutbox(private val real: AccountOutboxRepositoryImpl) : AccountOutboxRepository by real {
    @Volatile
    private var failing: Set<UUID> = emptySet()

    fun failOnlyFor(documents: Collection<UUID>) {
        failing = documents.toSet()
    }

    override fun persistInTransaction(message: OutboxMessage): Uni<Void> = if (message.aggregateId in failing) {
        Uni.createFrom().failure(IllegalStateException("forced outbox failure"))
    } else {
        real.persistInTransaction(message)
    }
}

/**
 * Retention, erasure and real cron behaviour for client-supplied documents (V48). Real HTTP and real
 * database trigger, and the REAL retention cron (shrunk to every second) — calling the
 * `@Scheduled` method directly would supply a Vert.x context the scheduler does not.
 */
@QuarkusTest
@TestProfile(ClientDocumentRetentionIT.Profile::class)
class ClientDocumentRetentionIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun getConfigOverrides() = mapOf(
            "openbank.protected-account.product-id" to ProtectedAccountApiIT.PRODUCT,
            "quarkus.scheduler.enabled" to "true",
            "openbank.protected-account.client-document-retention-cron" to "*/1 * * * * ?",
            "openbank.protected-account.client-document-retention-page-size" to "2",
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(
            StubPartyDirectory::class.java,
            VerifiedCourtNotice::class.java,
            FailableOutbox::class.java,
        )

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaRedisTestResource::class.java,
                mapOf("db" to "openbank_accounts_client_doc_retention_it"),
            ),
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var outbox: FailableOutbox

    @Inject
    lateinit var objectMapper: ObjectMapper

    @Inject
    lateinit var redis: ReactiveRedisDataSource

    @BeforeEach
    fun resetTestDoubles() {
        outbox.failOnlyFor(emptyList())
    }

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    /** No stored row or event of this document may still carry the seeded reference or file name. */
    private fun assertNoPersonalText(document: UUID) {
        val row = db.query("SELECT to_jsonb(d)::text FROM protected_account_client_documents d WHERE id = ?", document)
        val events = db.query(
            "SELECT string_agg(to_jsonb(o)::text, ' ') FROM account_outbox o WHERE aggregate_id = ?",
            document,
        )
        assertThat(events).contains("ClientDocumentErased")
        assertThat(row + events).doesNotContain(REFERENCE, FILE_NAME, "Dlu")
    }

    private fun seedDocument(request: UUID, retainUntilSql: String, id: UUID = UUID.randomUUID()): UUID = id.also {
        db.sql(
            "INSERT INTO protected_account_client_documents (id, request_id, document_kind, reference, file_name, " +
                "content_type, size_bytes, content, supplied_by, supplied_at, retain_until) VALUES " +
                "(?, ?, 'IDENTITY_DOCUMENT', ?, ?, 'application/pdf', ?, ?, 'front-op', now(), $retainUntilSql)",
            id,
            request,
            REFERENCE,
            FILE_NAME,
            PDF.size,
            PDF,
        )
    }

    private fun col(column: String, id: UUID): String? =
        db.query("SELECT $column FROM protected_account_client_documents WHERE id = ?", id)

    private fun erasureEvents(documentId: UUID): List<JsonNode> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT payload FROM account_outbox WHERE aggregate_id = ? " +
                "AND event_type = 'ClientDocumentErased' ORDER BY created_at",
        ).use { statement ->
            statement.setObject(1, documentId)
            statement.executeQuery().use { rows ->
                generateSequence { rows.takeIf { it.next() }?.getString(1) }
                    .map(objectMapper::readTree).toList()
            }
        }
    }

    private fun erase(request: UUID, doc: UUID, reason: String) =
        given().header("Idempotency-Key", UUID.randomUUID().toString()).contentType(ContentType.JSON)
            .body(mapOf("reason" to reason))
            .post("${ProtectedAccountApiIT.PATH}/$request/client-documents/$doc/erasure")

    @Test
    @TestSecurity(user = "dpo", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo"),
            Claim(key = "sub", value = "dpo"),
        ],
    )
    fun `failed durable audit rolls back erasure and retry records exactly the winner`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() + interval '10 years'")
        outbox.failOnlyFor(listOf(doc))

        erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(422)
        assertThat(col("encode(content, 'escape')", doc)).isEqualTo(String(PDF))
        assertThat(col("reference", doc)).isEqualTo(REFERENCE)
        assertThat(col("erased_at", doc)).isNull()
        assertThat(erasureEvents(doc)).isEmpty()

        outbox.failOnlyFor(emptyList())
        val first = erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(200).extract().jsonPath()
        assertThat(col("content", doc)).isNull()
        assertThat(erasureEvents(doc)).singleElement().satisfies({ event ->
            assertThat(event["aggregateId"].asText()).isEqualTo(doc.toString())
            assertThat(event["requestId"].asText()).isEqualTo(request.toString())
            assertThat(event["actorId"].asText()).isEqualTo("dpo")
            assertThat(event["actorType"].asText()).isEqualTo("HUMAN")
            assertThat(event["reason"].asText()).isEqualTo("DATA_SUBJECT_REQUEST")
            assertThat(event["occurredAt"].asText()).isEqualTo(first.getString("erasedAt"))
            assertThat(event["sourceService"].asText()).isEqualTo("account-service")
        })

        val replay = erase(request, doc, "LEGAL_ORDER").then().statusCode(200).extract().jsonPath()
        assertThat(replay.getString("erasedAt")).isEqualTo(first.getString("erasedAt"))
        assertThat(replay.getString("erasureReason")).isEqualTo("DATA_SUBJECT_REQUEST")
        assertThat(erasureEvents(doc)).hasSize(1)
    }

    @Test
    @TestSecurity(user = "dpo", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo"),
            Claim(key = "sub", value = "dpo"),
        ],
    )
    fun `compliance erases content, the row stays as an immutable tombstone`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() + interval '10 years'")
        assertThat(col("content_sha256", doc)).hasSize(64)

        val first = erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(200).extract().jsonPath()
        assertThat(first.getString("erasedBy")).isEqualTo("dpo")
        assertThat(first.getString("erasureReason")).isEqualTo("DATA_SUBJECT_REQUEST")
        // reference and file name may name a person: neither survives, in the row or in the audit event
        assertThat(first.getMap<String, Any>("")).doesNotContainKeys("reference", "fileName")
        assertThat(col("reference", doc)).isEqualTo("ERASED")
        assertThat(col("file_name", doc)).isNull()
        assertNoPersonalText(doc)
        assertThat(col("content", doc)).isNull()
        assertThat(col("content_sha256", doc)).isNull()
        assertThat(col("size_bytes", doc)).isEqualTo(PDF.size.toString())

        // idempotent: a second erasure returns the same tombstone and changes nothing
        val second = erase(request, doc, "LEGAL_ORDER").then().statusCode(200).extract().jsonPath()
        assertThat(second.getString("erasedAt")).isEqualTo(first.getString("erasedAt"))
        assertThat(second.getString("erasureReason")).isEqualTo("DATA_SUBJECT_REQUEST")
        assertThat(erasureEvents(doc)).singleElement().satisfies({ event ->
            assertThat(event["actorId"].asText()).isEqualTo("dpo")
            assertThat(event["reason"].asText()).isEqualTo("DATA_SUBJECT_REQUEST")
        })

        // the tombstone can neither be rewritten, un-erased nor deleted
        assertThatThrownBy {
            db.sql("UPDATE protected_account_client_documents SET erasure_reason = 'LEGAL_ORDER' WHERE id = ?", doc)
        }.hasMessageContaining("append-only")
        assertThatThrownBy {
            db.sql(
                "UPDATE protected_account_client_documents SET erased_at = NULL, " +
                    "erased_by = NULL, erasure_reason = NULL WHERE id = ?",
                doc,
            )
        }.hasMessageContaining("append-only")
        assertThatThrownBy { db.sql("DELETE FROM protected_account_client_documents WHERE id = ?", doc) }
            .hasMessageContaining("append-only")
    }

    private fun directErasure(id: UUID, set: String, reason: String = "LEGAL_ORDER") = db.sql(
        "UPDATE protected_account_client_documents SET content = NULL, erased_at = now(), erased_by = 'x', " +
            "erasure_reason = '$reason', $set WHERE id = ?",
        id,
    )

    @Test
    fun `the database refuses an erasure that keeps the reference or file name, or touches anything else`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() + interval '10 years'")
        val cleared = "file_name = NULL, reference = 'ERASED'"
        listOf(
            "file_name = NULL",
            "reference = 'ERASED'",
            "file_name = NULL, reference = 'rewritten'",
            "$cleared, supplied_by = 'x'",
        ).forEach { set ->
            assertThatThrownBy { directErasure(doc, set) }.describedAs(set).hasMessageContaining("append-only")
        }
        // the retention reason is reserved to expired rows at the database boundary too
        assertThatThrownBy { directErasure(doc, cleared, "RETENTION_EXPIRED") }.hasMessageContaining("retention has")
        assertThat(col("content", doc)).isNotNull()

        // the table itself refuses a tombstone that keeps either, without the trigger
        listOf("'ERASED', 'x.pdf'", "'x', NULL").forEach { kept ->
            assertThatThrownBy {
                db.sql(
                    "INSERT INTO protected_account_client_documents (id, request_id, document_kind, reference, " +
                        "file_name, supplied_by, supplied_at, retain_until, erased_at, erased_by, erasure_reason) " +
                        "VALUES (?, ?, 'OTHER', $kept, 'front-op', now(), now(), now(), 'x', 'LEGAL_ORDER')",
                    UUID.randomUUID(),
                    request,
                )
            }.describedAs(kept).hasMessageContaining("chk_pa_client_doc_erased_empty")
        }

        // the same statement with both cleared is the one permitted update
        directErasure(doc, cleared)
        assertThat(col("reference", doc)).isEqualTo("ERASED")
    }

    @Test
    @TestSecurity(user = "dpo", roles = ["ROLE_COMPLIANCE", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo"),
            Claim(key = "sub", value = "dpo"),
        ],
    )
    fun `redis never holds a personal value and after erasure no table does either`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val markers = List(3) { "marker-${UUID.randomUUID()}" }
        val (reference, fileName, content) = markers
        val key = UUID.randomUUID().toString()
        val body = mapOf(
            "kind" to "IDENTITY_DOCUMENT",
            "reference" to reference,
            "fileName" to fileName,
            "contentType" to "application/pdf",
            "contentBase64" to Base64.getEncoder().encodeToString(content.toByteArray()),
        )
        fun handOver() = given().header("Idempotency-Key", key).contentType(ContentType.JSON).body(body)
            .post("${ProtectedAccountApiIT.PATH}/$request/client-documents").then().statusCode(201).extract()
        val doc = UUID.fromString(handOver().jsonPath().getString("id"))

        // control: the scan does find each value while it is stored, and in no second place
        markers.forEach { assertThat(tablesHolding(it)).containsExactly("protected_account_client_documents") }
        // control: the replay record is there and readable, so an absent marker means something
        val afterHandOver = redisValues()
        assertThat(afterHandOver.filterKeys { it.contains(key) }.values).singleElement().asString().contains("$doc")

        erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(200)

        assertThat(erasureEvents(doc)).hasSize(1)
        assertThat(col("reference", doc)).isEqualTo("ERASED")
        markers.forEach { assertThat(tablesHolding(it)).isEmpty() }
        val afterErasure = redisValues()
        val replay = handOver()
        assertThat(replay.header("X-Idempotency-Replayed")).isEqualTo("true")
        assertThat(replay.jsonPath().getString("id")).isEqualTo(doc.toString())
        assertThat(afterErasure.keys).anyMatch { it.contains(key) }
        // soft, so a leak reports the hand-over and the erasure state separately
        SoftAssertions.assertSoftly { softly ->
            markers.forEach { marker ->
                softly.assertThat(afterHandOver.toString()).describedAs("after hand-over").doesNotContain(marker)
                softly.assertThat(afterErasure.toString()).describedAs("after erasure").doesNotContain(marker)
                softly.assertThat(replay.asString()).describedAs("replay after erasure").doesNotContain(marker)
            }
        }
    }

    /** Every public table with a row whose text form carries [value], as text or as hex-rendered bytea. */
    private fun tablesHolding(value: String): List<String> = dataSource.connection.use { c ->
        val tables = c.createStatement().use { s ->
            s.executeQuery(
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name",
            ).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        assertThat(tables).contains("account_outbox", "protected_account_client_documents")
        tables.filter { table ->
            c.prepareStatement("SELECT count(*) FROM \"$table\" t WHERE t::text LIKE ? OR t::text LIKE ?").use { s ->
                s.setString(1, "%$value%")
                s.setString(2, "%${HexFormat.of().formatHex(value.toByteArray())}%")
                s.executeQuery().use { rows -> rows.next() && rows.getLong(1) > 0 }
            }
        }
    }

    /** Every key with its value; a key of another type fails the scan instead of being skipped. */
    private fun redisValues(): Map<String, String?> = redis.key().keys("*").await().indefinitely().associateWith {
        assertThat(redis.key().type(it).await().indefinitely()).describedAs(it).isEqualTo(RedisValueType.STRING)
        redis.value(String::class.java).get(it).await().indefinitely()
    }

    @Test
    @TestSecurity(user = "dpo", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo"),
            Claim(key = "sub", value = "dpo"),
        ],
    )
    fun `erasure guards - retention reason reserved, wrong request 404, key required`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() + interval '10 years'")
        erase(request, doc, "RETENTION_EXPIRED").then().statusCode(400)
        erase(UUID.randomUUID(), doc, "DATA_SUBJECT_REQUEST").then().statusCode(404)
        given().contentType(ContentType.JSON).body(mapOf("reason" to "LEGAL_ORDER"))
            .post("${ProtectedAccountApiIT.PATH}/$request/client-documents/$doc/erasure").then().statusCode(400)
        assertThat(col("content", doc)).isNotNull()
    }

    @Test
    @TestSecurity(user = "front-op", roles = ["ROLE_OPERATOR", "ROLE_SUPERVISOR", "ROLE_LEGAL_INTAKE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "front-op"),
            Claim(key = "sub", value = "front-op"),
        ],
    )
    fun `front-line cannot erase a client document`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() + interval '10 years'")
        erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(403)
        assertThat(col("content", doc)).isNotNull()
    }

    @Test
    fun `the real retention cron erases expired content and leaves the rest`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val expired = seedDocument(request, "now() - interval '1 day'")
        val current = seedDocument(request, "now() + interval '1 day'")
        val deadline = System.nanoTime() + 20_000_000_000L
        while (col("erased_at", expired) == null && System.nanoTime() < deadline) Thread.sleep(200)
        assertThat(col("erasure_reason", expired)).isEqualTo("RETENTION_EXPIRED")
        assertThat(col("erased_by", expired)).isEqualTo("system:client-document-retention")
        assertThat(col("content", expired)).isNull()
        assertThat(col("reference", expired)).isEqualTo("ERASED")
        assertThat(col("file_name", expired)).isNull()
        assertNoPersonalText(expired)
        assertThat(col("content", current)).isNotNull()
        assertThat(col("reference", current)).isEqualTo(REFERENCE)
        assertThat(col("erased_at", current)).isNull()
    }

    /** Page size is 2 here: five older rows that always fail fill more than two pages ahead of the healthy one. */
    @Test
    fun `documents whose erasure keeps failing do not starve the ones behind them`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val poisoned = List(5) { UUID.randomUUID() }
        outbox.failOnlyFor(poisoned)
        // one shared deadline, so the page boundary falls inside a tie and the id half of the key is used
        poisoned.forEach { seedDocument(request, "timestamptz '2020-01-01T00:00:00Z'", it) }
        val healthy = seedDocument(request, "timestamptz '2020-01-02T00:00:00Z'")

        val deadline = System.nanoTime() + 20_000_000_000L
        while (col("erased_at", healthy) == null && System.nanoTime() < deadline) Thread.sleep(200)

        assertThat(col("erasure_reason", healthy)).isEqualTo("RETENTION_EXPIRED")
        poisoned.forEach { assertThat(col("erased_at", it)).isNull() }
    }

    @Test
    @TestSecurity(user = "dpo-race", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = UI),
            Claim(key = "preferred_username", value = "dpo-race"),
            Claim(key = "sub", value = "dpo-race"),
        ],
    )
    fun `an API race with the retention sweep audits only the winner and its stored tombstone`() {
        val request = db.seedPending(UUID.randomUUID(), today)
        val doc = seedDocument(request, "now() - interval '1 day'")

        erase(request, doc, "LEGAL_ORDER").then().statusCode(200)
        val deadline = System.nanoTime() + 20_000_000_000L
        while (col("erased_at", doc) == null && System.nanoTime() < deadline) Thread.sleep(50)

        val storedReason = col("erasure_reason", doc)
        val storedActor = col("erased_by", doc)
        assertThat(erasureEvents(doc)).singleElement().satisfies({ event ->
            assertThat(event["actorId"].asText()).isEqualTo(storedActor)
            assertThat(event["reason"].asText()).isEqualTo(storedReason)
            if (storedReason == "RETENTION_EXPIRED") {
                assertThat(event["actorType"].asText()).isEqualTo("SYSTEM")
            } else {
                assertThat(event["actorType"].asText()).isEqualTo("HUMAN")
            }
        })
    }

    companion object {
        const val UI = "openbank-admin-ui"
        const val REFERENCE = "OP Jan Dluznik 123456"
        const val FILE_NAME = "Jan_Dluznik_OP.pdf"
        val PDF = "%PDF-1.4 test".toByteArray()
    }
}
