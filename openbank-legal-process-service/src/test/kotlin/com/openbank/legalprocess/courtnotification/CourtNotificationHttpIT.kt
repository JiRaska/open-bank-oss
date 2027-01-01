// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import com.openbank.legalprocess.reply.LegalBasis
import com.openbank.legalprocess.reply.PostgresReplyStore
import com.openbank.legalprocess.reply.ReplyActor
import com.openbank.legalprocess.reply.ReplyRulesTest
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * The deployed wiring: an event delivered on the REAL channel (`court-notification-events-in`,
 * swapped to the in-memory connector in %test) becomes an obligation, served by the HTTP API
 * exactly as openapi.yaml declares, and its notice is drafted through the reply machinery.
 */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class CourtNotificationHttpIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var replies: PostgresReplyStore

    @Inject
    @Any
    lateinit var connector: InMemoryConnector

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-officer-subject"),
            Claim(key = "preferred_username", value = "officer-subject"),
        ],
    )
    fun `an event on the channel becomes an obligation whose notice is drafted to the court`() {
        val party = UUID.randomUUID()
        val notice = courtNotice(party)
        val eventId = UUID.randomUUID()
        publish(eventId, party)
        val id = awaitObligation(eventId)

        val list = send("GET", "/legal-court-notifications", null, "listOpenCourtNotifications")
        assertEquals(200, list.status)
        val item = list.body["items"].first { it["notificationId"].asText() == id.toString() }
        assertEquals(SCHEMA_REQUIRED, item.fieldNames().asSequence().toSet())
        assertEquals(notice.toString(), item["receiptId"].asText())
        assertEquals("OPEN", item["status"].asText())
        assertEquals(200, send("GET", "/legal-court-notifications/$id", null, "readCourtNotification").status)
        assertEquals(
            404,
            send("GET", "/legal-court-notifications/${UUID.randomUUID()}", null, "readCourtNotification").status,
        )

        // The body may not choose the recipient or the deadline.
        val override = body(""","recipientOverride":{"databoxId":"zzz9999","reason":"x"}""")
        assertEquals(
            400,
            send("POST", "/legal-court-notifications/$id/notice", override, "draftCourtNotificationNotice").status,
        )
        assertEquals(
            400,
            send(
                "POST",
                "/legal-court-notifications/$id/notice",
                body(""","dueDate":"2027-01-31""""),
                "draftCourtNotificationNotice",
            ).status,
        )

        val created = send("POST", "/legal-court-notifications/$id/notice", body(), "draftCourtNotificationNotice")
        assertEquals(201, created.status)
        assertEquals("abc1234", created.body["recipientBox"].asText())
        assertEquals("STATUTORY", created.body["dueSource"].asText())
        assertEquals("2026-12-17", created.body["dueDate"].asText())
        val again = send("POST", "/legal-court-notifications/$id/notice", body(), "draftCourtNotificationNotice")
        assertEquals(409, again.status)
        assertEquals("OBLIGATION_ALREADY_DRAFTED", again.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "intake-person", roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-intake-person"),
            Claim(key = "preferred_username", value = "intake-person"),
        ],
    )
    fun `intake staff cannot read or draft court notifications`() {
        assertEquals(403, send("GET", "/legal-court-notifications", null, "listOpenCourtNotifications").status)
        assertEquals(
            403,
            send(
                "POST",
                "/legal-court-notifications/${UUID.randomUUID()}/notice",
                body(),
                "draftCourtNotificationNotice",
            ).status,
        )
    }

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER, LEGAL_RESTRICTED])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-officer-subject"),
            Claim(key = "preferred_username", value = "officer-subject"),
        ],
    )
    fun `an officer, even with restricted clearance, cannot list unmatched duties`() {
        assertEquals(
            403,
            send("GET", "/legal-court-notifications/unmatched", null, "listUnmatchedCourtNotifications").status,
        )
    }

    @Test
    @TestSecurity(user = "supervisor-subject", roles = [LEGAL_SUPERVISOR, LEGAL_RESTRICTED])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-supervisor-subject"),
            Claim(key = "preferred_username", value = "supervisor-subject"),
        ],
    )
    fun `a cleared supervisor lists an unmatched duty that the per-court list never shows`() {
        val eventId = UUID.randomUUID()
        publish(eventId, UUID.randomUUID())
        val id = awaitObligation(eventId)
        val unmatched = send("GET", "/legal-court-notifications/unmatched", null, "listUnmatchedCourtNotifications")
        assertEquals(200, unmatched.status)
        val item = unmatched.body["items"].first { it["notificationId"].asText() == id.toString() }
        assertEquals("UNMATCHED", item["status"].asText())
        assertTrue(item["receiptId"].isNull)
        val open = send("GET", "/legal-court-notifications", null, "listOpenCourtNotifications")
        assertTrue(open.body["items"].none { it["notificationId"].asText() == id.toString() })
        assertEquals(404, send("GET", "/legal-court-notifications/$id", null, "readCourtNotification").status)
    }

    // ----------------------------------------------------------------------------------------

    private data class Answer(val status: Int, val body: JsonNode)

    private fun publish(eventId: UUID, party: UUID) {
        val record = ConsumerRecord<String, String>(
            "openbank.accounts.account.created",
            0,
            0L,
            "k",
            """{"aggregateId":"${UUID.randomUUID()}","partyId":"$party","accountId":"${UUID.randomUUID()}",
                "establishedOn":"2026-12-10"}""",
        ).apply {
            headers().add(OutboxKafkaHeaders.HEADER_EVENT_TYPE, "ProtectedAccountEstablished".toByteArray())
            headers().add(OutboxKafkaHeaders.HEADER_EVENT_ID, eventId.toString().toByteArray())
        }
        connector.source<ConsumerRecord<String, String>>("court-notification-events-in").send(record)
    }

    private fun awaitObligation(eventId: UUID): UUID {
        val deadline = Instant.now().plus(Duration.ofSeconds(20))
        var found = obligationOf(eventId)
        while (found == null && Instant.now().isBefore(deadline)) {
            Thread.sleep(POLL_MILLIS)
            found = obligationOf(eventId)
        }
        return found ?: error("no obligation recorded for $eventId")
    }

    private fun obligationOf(eventId: UUID): UUID? = dataSource.connection.use { c ->
        val sql = c.prepareStatement("SELECT notification_id FROM legal_court_notification WHERE event_id = ?")
        sql.use {
            it.setObject(1, eventId)
            val rows = it.executeQuery()
            rows.use { r -> r.takeIf { r.next() }?.getObject(1, UUID::class.java) }
        }
    }

    private fun send(method: String, path: String, payload: String?, operationId: String): Answer {
        val request = HttpRequest.newBuilder(URI.create(api.toString() + path))
        if (payload != null) {
            request.header(
                "Content-Type",
                "application/json",
            ).method(method, HttpRequest.BodyPublishers.ofString(payload))
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody())
        }
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
        assertTrue(
            response.statusCode().toString() in CONTRACT.getValue(operationId),
            "$operationId answered ${response.statusCode()}, undeclared in openapi.yaml",
        )
        val text = response.body().decodeToString()
        val body = if (text.startsWith("{") || text.startsWith("[")) json.readTree(text) else json.nullNode()
        return Answer(response.statusCode(), body)
    }

    private fun body(extra: String = ""): String {
        val pdf = Base64.getEncoder().encodeToString(ReplyRulesTest.pdfA("oznameni.pdf").content)
        return """{"legalBasis":"COURT_EXECUTOR","disclosedFields":["ACCOUNT_EXISTENCE"],"restricted":false,
            "annotation":"Oznámení o zřízení chráněného účtu",
            "attachments":[{"fileName":"oznameni.pdf","mimeType":"application/pdf","contentBase64":"$pdf"}]$extra}"""
    }

    private fun courtNotice(party: UUID): UUID {
        val id = SEQUENCE.incrementAndGet().toString()
        val source = pki.sign(TestPki.envelope(id))
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-12-01T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val outcome = IsdsImport("synthetic-inbox", downloads, PostgresLegalDeliveryInbox(dataSource), verifier)
            .importMessage(id)
        val receiptId = (outcome as LegalDeliveryOutcome.Received).receiptId
        replies.classify(
            receiptId,
            ReplyActor(
                InboxOperator("intake-subject", listOf("isds:synthetic-inbox")),
                supervisor = false,
                restrictedClearance = true,
                personSub = "sub-intake-subject",
            ),
            false,
            setOf(LegalBasis.COURT_EXECUTOR),
            "court notice §304d(3)",
        )
        dataSource.connection.use { c ->
            c.prepareStatement(
                "INSERT INTO legal_court_notice_attestation (receipt_id, debtor_party_id, actor_subject) VALUES (?, ?, ?)",
            ).use {
                it.setObject(1, receiptId)
                it.setObject(2, party)
                it.setString(3, "intake-subject")
                it.executeUpdate()
            }
        }
        return receiptId
    }

    private companion object {
        const val POLL_MILLIS = 100L
        val SEQUENCE = AtomicInteger(9600)

        @Suppress("UNCHECKED_CAST")
        val SPEC: Map<String, kotlin.Any> = CourtNotificationHttpIT::class.java.getResourceAsStream("/openapi.yaml")!!
            .use { Yaml().load(it) as Map<String, kotlin.Any> }

        @Suppress("UNCHECKED_CAST")
        val CONTRACT: Map<String, Set<String>> = (SPEC["paths"] as Map<String, Map<String, kotlin.Any>>).values
            .flatMap { item -> item.filterKeys { it in setOf("get", "post") }.values }
            .map { it as Map<String, kotlin.Any> }
            .associate { op ->
                op["operationId"] as String to (op["responses"] as Map<String, kotlin.Any>).keys.toSet()
            }

        @Suppress("UNCHECKED_CAST")
        val SCHEMA_REQUIRED: Set<String> =
            ((SPEC["components"] as Map<String, kotlin.Any>)["schemas"] as Map<String, kotlin.Any>)
                .let { it["CourtNotification"] as Map<String, kotlin.Any> }
                .let { (it["required"] as List<String>).toSet() }
    }
}
