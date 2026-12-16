// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.infrastructure.persistence.repository.AccountOutboxRepositoryImpl
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.junit.mockito.InjectSpy
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.mutiny.Uni
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.reset
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Retention, erasure and real cron behaviour for client-supplied documents (V46). Real HTTP and real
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
            "openbank.outbox.dispatch-enabled" to "false",
        )

        override fun getEnabledAlternatives(): MutableSet<Class<*>> = mutableSetOf(
            StubPartyDirectory::class.java,
            VerifiedCourtNotice::class.java,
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

    @InjectSpy
    lateinit var outbox: AccountOutboxRepositoryImpl

    @Inject
    lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun resetTestDoubles() {
        reset(outbox)
    }

    private val db get() = ProtectedAccountDb(dataSource)
    private val today = LocalDate.now(ZoneId.of("Europe/Prague"))

    private fun seedDocument(request: UUID, retainUntilSql: String): UUID = UUID.randomUUID().also { id ->
        db.sql(
            "INSERT INTO protected_account_client_documents (id, request_id, document_kind, reference, file_name, " +
                "content_type, size_bytes, content, supplied_by, supplied_at, retain_until) VALUES " +
                "(?, ?, 'IDENTITY_DOCUMENT', 'ref-1', 'id.pdf', 'application/pdf', ?, ?, 'front-op', now(), $retainUntilSql)",
            id,
            request,
            PDF.size,
            PDF,
        )
    }

    private fun col(column: String, id: UUID): String? =
        db.query("SELECT $column FROM protected_account_client_documents WHERE id = ?", id)

    private fun erasureEvents(documentId: UUID): List<JsonNode> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT payload FROM account_outbox WHERE aggregate_id = ? AND event_type = 'ClientDocumentErased' ORDER BY created_at",
        ).use { statement ->
            statement.setObject(1, documentId)
            statement.executeQuery().use { rows ->
                generateSequence { rows.takeIf { it.next() }?.getString(1) }
                    .map(objectMapper::readTree).toList()
            }
        }
    }

    private fun anyOutboxMessage(): OutboxMessage = org.mockito.ArgumentMatchers.any(OutboxMessage::class.java)
        ?: OutboxMessage(aggregateId = UUID(0, 0), eventType = "matcher", payload = "{}")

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
        doReturn(Uni.createFrom().failure<Void>(IllegalStateException("forced outbox failure")))
            .`when`(outbox).persistInTransaction(anyOutboxMessage())

        erase(request, doc, "DATA_SUBJECT_REQUEST").then().statusCode(422)
        assertThat(col("content", doc)).isNotNull()
        assertThat(col("erased_at", doc)).isNull()
        assertThat(erasureEvents(doc)).isEmpty()

        reset(outbox)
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
        assertThat(first.getString("reference")).isEqualTo("ref-1")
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
                "UPDATE protected_account_client_documents SET erased_at = NULL, erased_by = NULL, erasure_reason = NULL WHERE id = ?",
                doc,
            )
        }.hasMessageContaining("append-only")
        assertThatThrownBy { db.sql("DELETE FROM protected_account_client_documents WHERE id = ?", doc) }
            .hasMessageContaining("append-only")

        // an erasure may not touch any other column
        val other = seedDocument(request, "now() + interval '10 years'")
        assertThatThrownBy {
            db.sql(
                "UPDATE protected_account_client_documents SET content = NULL, erased_at = now(), erased_by = 'x', " +
                    "erasure_reason = 'LEGAL_ORDER', reference = 'rewritten' WHERE id = ?",
                other,
            )
        }.hasMessageContaining("append-only")
        assertThat(col("content", other)).isNotNull()

        // the retention reason is reserved to expired rows at the database boundary too
        assertThatThrownBy {
            db.sql(
                "UPDATE protected_account_client_documents SET content = NULL, erased_at = now(), erased_by = 'x', " +
                    "erasure_reason = 'RETENTION_EXPIRED' WHERE id = ?",
                other,
            )
        }.hasMessageContaining("retention")
        assertThat(col("content", other)).isNotNull()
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
        assertThat(col("content", current)).isNotNull()
        assertThat(col("erased_at", current)).isNull()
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
        val PDF = "%PDF-1.4 test".toByteArray()
    }
}
