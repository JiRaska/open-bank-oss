// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess

import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsMailboxPoll
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.isds.PostgresIsdsPoll
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.testing.containers.PostgresBase
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The fleet's shared Postgres resource (lifecycle evidence, ADR-0273) plus the per-JVM test trust
 * anchors, so HTTP tests verify the same signatures as [TestPki.shared] produces.
 */
class LegalInboxDatabase : PostgresBase(RESOURCE_SCOPE_ID) {
    override fun start(): Map<String, String> =
        postgresConfig(startPostgres()) + ("legal.isds.trust-anchors-path" to TestPki.sharedAnchors.toString())

    private companion object {
        val RESOURCE_SCOPE_ID = Ids.randomId().toString()
    }
}

@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class LegalInboxHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @TestHTTPResource("/api/v1/legal-inbox")
    lateinit var url: URI

    @TestHTTPResource("/api/v1/internal/court-notice-verification")
    lateinit var verificationUrl: URI

    private val client = HttpClient.newHttpClient()
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))

    @Test
    @TestSecurity(user = "operator-subject", roles = [LEGAL_INTAKE])
    fun `import to HTTP queue original extraction and concurrent assignment persists audit`() {
        val source = pki.sign(TestPki.envelope("231"))
        val id = import("synthetic-inbox", "231", source)
        val hidden = import("other-mailbox", "231", source)

        val list = request()
        assertEquals(200, list.statusCode())
        val body = list.body().decodeToString()
        assertTrue(body.contains(id.toString()))
        assertTrue(body.contains("\"signatureStatus\":\"VERIFIED\""))
        assertFalse(body.contains(hidden.toString()))
        assertEquals(404, request("/$hidden").statusCode())
        assertEquals(404, request("/$hidden/originals/message").statusCode())

        assertArrayEquals(source, request("/$id/originals/message").body())
        assertEquals(200, request("/$id/originals/delivery").statusCode())
        assertEquals(200, request("/$id/extract", "").statusCode())
        val draft = request("/$id").body().decodeToString()
        assertTrue(draft.contains("Zkušební návrh"))
        assertTrue(draft.contains("REF-231"))
        assertTrue(draft.contains("\"attachmentCount\":1"))

        val requests = listOf("ENFORCEMENT_CZ", "LEGAL_REVIEW_CZ").map { team ->
            client.sendAsync(assignment(id, team, 0), HttpResponse.BodyHandlers.discarding())
        }
        val outcomes = requests.map { it.get(20, TimeUnit.SECONDS).statusCode() }.sorted()
        assertEquals(listOf(200, 409), outcomes)
        assertTrue(request("/$id").body().decodeToString().contains("\"revision\":1"))
        assertEquals(
            listOf("DOWNLOAD_MESSAGE", "DOWNLOAD_DELIVERY", "EXTRACT", "READ_DRAFT", "ASSIGN", "READ_DRAFT"),
            audit(id),
        )
        assertEquals(emptyList<String>(), audit(hidden))
        assertTrue(accessAudit("operator-subject").contains("LIST"))
    }

    @Test
    @TestSecurity(user = "operator-subject", roles = [LEGAL_OFFICER])
    fun `an unverified original is never extracted into a draft`() {
        // Negative case: a well-formed envelope signed outside the ISDS trust anchors.
        val forged = pki.sign(TestPki.envelope("240"), trusted = false)
        val id = import("synthetic-inbox", "240", forged)
        assertEquals(200, request("/$id/extract", "").statusCode())
        val detail = request("/$id").body().decodeToString()
        assertTrue(detail.contains("MANUAL_REVIEW"))
        assertTrue(detail.contains("\"signatureStatus\":\"UNVERIFIED\""))
        assertFalse(detail.contains("Zkušební návrh"), "metadata from an unverified original must not surface")
    }

    @Test
    @TestSecurity(user = "operator-subject", roles = [LEGAL_OFFICER])
    fun `extracts the namespace returned by the public ISDS test`() {
        val id =
            import("synthetic-inbox", "239", pki.sign(TestPki.envelope("239", "http://isds.czechpoint.cz/v20/message")))
        assertEquals(200, request("/$id/extract", "").statusCode())
        val draft = request("/$id").body().decodeToString()
        assertTrue(draft.contains("REF-239"))
    }

    @Test
    @TestSecurity(user = "view-only-subject", roles = [LEGAL_APPROVER])
    fun `an approver reads metadata but gets neither evidence nor assignment, and the read is audited`() {
        val id = import("synthetic-inbox", "232", pki.sign(TestPki.envelope("232")))
        assertEquals(200, request("/$id").statusCode())
        assertEquals(403, request("/$id/originals/message").statusCode())
        assertEquals(403, request("/$id/extract", "").statusCode())
        val response = client.send(assignment(id, "LEGAL_REVIEW_CZ", 0), HttpResponse.BodyHandlers.discarding())
        assertEquals(403, response.statusCode())
        assertEquals(listOf("READ_RECEIPT"), audit(id, "view-only-subject"))
    }

    @Test
    @TestSecurity(user = "admin-subject", roles = ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_AUDITOR"])
    fun `no non-legal role reaches the legal inbox`() {
        assertEquals(403, request().statusCode())
        assertEquals(403, request("/isds-runs").statusCode())
    }

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER])
    fun `an officer reads evidence but cannot assign`() {
        val id = import("synthetic-inbox", "233", pki.sign(TestPki.envelope("233")))
        assertEquals(200, request("/$id/originals/message").statusCode())
        val response = client.send(assignment(id, "LEGAL_REVIEW_CZ", 0), HttpResponse.BodyHandlers.discarding())
        assertEquals(403, response.statusCode())
    }

    @Test
    @TestSecurity(user = "runs-subject", roles = [LEGAL_APPROVER])
    fun `run history is scoped to granted mailboxes and its read is audited`() {
        val start = Instant.parse("2026-06-01T12:00:00Z")
        val empty = IsdsSoapDownloads.usingTransport { _, _ -> TestPki.listing(emptyList()) }
        val store = PostgresIsdsPoll(dataSource)
        val inbox = PostgresLegalDeliveryInbox(dataSource)
        IsdsMailboxPoll(store, inbox, empty, verifier, "synthetic-inbox", start).run(start.plusSeconds(300))
        IsdsMailboxPoll(store, inbox, empty, verifier, "other-history", start).run(start.plusSeconds(300))

        val result = request("/isds-runs")
        assertEquals(200, result.statusCode())
        val body = result.body().decodeToString()
        assertTrue(body.contains("synthetic-inbox") && body.contains("COMPLETE"))
        assertFalse(body.contains("other-history"))
        assertEquals(listOf("ISDS_RUNS"), accessAudit("runs-subject"))
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE, "ROLE_API"])
    fun `court notice verification needs verified evidence and a matching intake attestation`() {
        val debtor = UUID.randomUUID()
        val id = import("synthetic-inbox", "241", pki.sign(TestPki.envelope("241")))
        assertEquals(200, request("/$id/extract", "").statusCode())

        assertVerification("241", "REF-241", debtor, "UNVERIFIED")
        assertEquals(200, attestation(id, debtor, 0).statusCode())
        assertVerification("241", "REF-241", debtor, "VERIFIED")
        assertVerification("241", "OTHER-REF", debtor, "UNVERIFIED")
        assertVerification("241", "REF-241", UUID.randomUUID(), "UNVERIFIED")
        assertVerification("missing", "REF-241", debtor, "UNVERIFIED")

        assertEquals(200, attestation(id, debtor, 0).statusCode())
        assertEquals(
            listOf(debtor.toString()),
            rows("SELECT debtor_party_id FROM legal_court_notice_attestation WHERE receipt_id = ?", id),
        )
        assertEquals(5, accessAudit("intake-subject").count { it == "COURT_NOTICE_VERIFY" })
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE, "ROLE_API"])
    fun `forged evidence and ambiguous message identities never verify`() {
        val debtor = UUID.randomUUID()
        val forged = import("synthetic-inbox", "242", pki.sign(TestPki.envelope("242"), trusted = false))
        assertEquals(200, request("/$forged/extract", "").statusCode())
        assertEquals(409, attestation(forged, debtor, 0).statusCode())
        assertVerification("242", "REF-242", debtor, "UNVERIFIED")

        val id = import("synthetic-inbox", "243", pki.sign(TestPki.envelope("243")))
        import("other-mailbox", "243", pki.sign(TestPki.envelope("243")))
        assertEquals(200, request("/$id/extract", "").statusCode())
        assertEquals(200, attestation(id, debtor, 0).statusCode())
        assertVerification("243", "REF-243", debtor, "UNVERIFIED")
    }

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER])
    fun `court notice attestation and machine verification reject unrelated roles`() {
        val id = import("synthetic-inbox", "244", pki.sign(TestPki.envelope("244")))
        assertEquals(200, request("/$id/extract", "").statusCode())
        assertEquals(403, attestation(id, UUID.randomUUID(), 0).statusCode())
        assertEquals(403, verificationRequest("244", "REF-244", UUID.randomUUID()).statusCode())
    }

    private fun assertVerification(message: String, reference: String, debtor: UUID, expected: String) {
        val response = verificationRequest(message, reference, debtor)
        assertEquals(200, response.statusCode())
        assertTrue(response.body().decodeToString().contains("\"verification\":\"$expected\""))
    }

    private fun verificationRequest(message: String, reference: String, debtor: UUID): HttpResponse<ByteArray> =
        client.send(
            HttpRequest.newBuilder(
                URI.create("$verificationUrl?sourceMessageId=$message&courtReference=$reference&debtorPartyId=$debtor"),
            ).build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )

    private fun attestation(id: UUID, debtor: UUID, revision: Int): HttpResponse<ByteArray> = client.send(
        HttpRequest.newBuilder(URI.create("$url/$id/court-notice-attestation"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"debtorPartyId":"$debtor","expectedRevision":$revision}"""))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )

    private fun import(mailbox: String, id: String, source: ByteArray): UUID {
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-03-02T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val input = IsdsImport(mailbox, downloads, PostgresLegalDeliveryInbox(dataSource), verifier).importMessage(id)
        return (input as LegalDeliveryOutcome.Received).receiptId
    }

    private fun request(path: String = "", body: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI.create(url.toString() + path))
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body))
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun assignment(id: UUID, team: String, revision: Int) = HttpRequest
        .newBuilder(URI.create("$url/$id/assignment"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("""{"team":"$team","expectedRevision":$revision}"""))
        .build()

    private fun audit(id: UUID, subject: String = "operator-subject"): List<String> = rows(
        "SELECT action FROM legal_inbox_audit WHERE receipt_id = ? AND actor_subject = ? ORDER BY id",
        id,
        subject,
    )

    private fun accessAudit(subject: String): List<String> =
        rows("SELECT action FROM legal_inbox_access_audit WHERE actor_subject = ? ORDER BY id", subject)

    private fun rows(sql: String, vararg parameters: Any): List<String> = dataSource.connection.use { db ->
        db.prepareStatement(sql).use {
            parameters.forEachIndexed { i, p -> it.setObject(i + 1, p) }
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }
}
