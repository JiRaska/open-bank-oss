// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import com.openbank.legalprocess.reply.ReplyRulesTest
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource

private const val HOLDER_SUB = "direct-holder-sub"

/**
 * ADR-0406 D7: one clearance rule on every path. An admin who also holds `legal:restricted` directly
 * loses it for as long as an ordinary elevation is live: only the stored record decides. The test
 * policy permits the same legal reads in both cases so only the service can hide restricted rows.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class RestrictedClearanceHttpTest {
    @Inject
    internal lateinit var store: PostgresAdminElevationStore

    @Inject
    internal lateinit var settings: AdminElevationSettings

    @Inject
    internal lateinit var replySettings: ReplySettings

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var decisionPoint: PolicyDecisionPoint

    @ConfigProperty(name = "authz.enforce")
    lateinit var enforced: String

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val pki = TestPki.shared

    @AfterEach
    fun reset() {
        store.end(HOLDER_SUB)
    }

    @Test
    @TestSecurity(
        user = "direct-holder",
        roles = [ROLE_ADMIN, LEGAL_RESTRICTED],
        augmentors = [AdminElevationAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = HOLDER_SUB),
            Claim(key = "preferred_username", value = "direct-holder"),
        ],
    )
    fun `an ordinary elevation switches a directly held clearance off on every path`() {
        assertEquals("true", enforced)
        assertTrue(decisionPoint is LegalElevationTestPdp, "The test policy must permit every legal read")
        elevate(restricted = true)
        val receipt = restrictedReceipt()
        val case = restrictedCase()
        val reply = restrictedReply(receipt)
        val notification = courtNotification(receipt)
        val paths = listOf(
            "/legal-inbox/$receipt",
            "/legal-cases/$case",
            "/legal-cases/$case/restrictions",
            "/legal-replies/$reply",
            "/legal-court-notifications/$notification",
        )
        val lists = mapOf(
            "/legal-cases" to case,
            "/legal-replies" to reply,
            "/legal-court-notifications" to notification.toString(),
            "/legal-inbox" to receipt.toString(),
        )
        assertAnswers(200, paths, "control, approved restricted")
        assertListVisibility(lists, visible = true)
        store.end(HOLDER_SUB)

        elevate(restricted = false)
        assertAnswers(404, paths, "ordinary elevation")
        assertListVisibility(lists, visible = false)
    }

    private fun assertListVisibility(lists: Map<String, String>, visible: Boolean) = assertAll(
        lists.map { (path, id) ->
            Executable {
                val response = get(path)
                assertEquals(200, response.statusCode(), path)
                assertEquals(visible, response.body().contains(id), "restricted row in $path")
            }
        },
    )

    private fun assertAnswers(status: Int, paths: List<String>, whose: String) = assertAll(
        paths.map { path -> Executable { assertEquals(status, get(path).statusCode(), "$whose: $path") } },
    )

    private fun elevate(restricted: Boolean) {
        val request = ElevationRequest.validate(
            "Repair a stuck legal case for issue triage",
            "#18800",
            ELEVATABLE_ROLES.toList(),
            "WRITE",
            restricted,
        )
        val approval = settings.approvalRequired(restricted)
        val created = store.request(HOLDER_SUB, request, approval, settings.ttlFor(restricted))
        if (approval) store.approve(created.id, "second-admin-sub", settings, restricted)
    }

    private fun restrictedReceipt(): UUID {
        val message = pki.sign(TestPki.envelope(MESSAGE))
        val delivery = pki.sign(TestPki.deliveryXml(MESSAGE, 4, "2026-12-01T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", message)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val inbox = PostgresLegalDeliveryInbox(dataSource)
        val verifier = IsdsSignatureVerifier(listOf(pki.ca))
        val outcome = IsdsImport("synthetic-inbox", downloads, inbox, verifier).importMessage(MESSAGE)
        val id = (outcome as LegalDeliveryOutcome.Received).receiptId
        // Somebody else triages: whoever classifies a receipt may not draft its reply.
        execute(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES (?, TRUE, ARRAY['CRIMINAL_PROCEEDINGS'], 'synthetic classification', 'test-intake')",
            id,
        )
        return id
    }

    /** A duty matched to the restricted court notice. */
    private fun courtNotification(receipt: UUID): UUID {
        val event = Ids.randomId()
        val id = Ids.randomId()
        execute(
            "INSERT INTO legal_court_notification_trigger " +
                "(event_id, kind, request_id, party_id, account_id, due_date, court_count) " +
                "VALUES (?, 'ESTABLISHED', ?, ?, ?, DATE '2027-01-31', 1)",
            event,
            Ids.randomId(),
            Ids.randomId(),
            Ids.randomId(),
        )
        execute(
            "INSERT INTO legal_court_notification (notification_id, event_id, receipt_id, due_date) " +
                "VALUES (?, ?, ?, DATE '2027-01-31')",
            id,
            event,
            receipt,
        )
        return id
    }

    private fun execute(sql: String, vararg ids: UUID) = dataSource.connection.use { db ->
        db.prepareStatement(sql).use {
            ids.forEachIndexed { index, id -> it.setObject(index + 1, id) }
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun restrictedCase(): String {
        val evidence = byteArrayOf(1, 2, 3)
        replySettings.evidence.put(EVIDENCE, evidence, LocalDate.now().plusYears(1))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(evidence))
        val body = """{"reference":"CLEARANCE-1","restricted":true,"instrument":{
            "kind":"ENFORCEMENT","jurisdiction":"CZ","subjectPartyId":"${Ids.randomId()}",
            "issuedAt":"2026-12-01T08:00:00Z","servedAt":"2026-12-02T09:00:00Z","publishedAt":null,
            "triggerAt":"2026-12-02T09:00:00Z","knownAt":"2026-12-03T10:00:00Z","authorityReference":"EX-1",
            "evidenceReference":"$EVIDENCE","evidenceDigest":"$digest","packRevision":"cz-2026.1",
            "reviewData":{"authorityReference":"EX-1","requestedScope":"ACCOUNT_BALANCE"}}}"""
        return created(post("/legal-cases", body), "caseId")
    }

    private fun restrictedReply(receipt: UUID): String {
        val pdf = Base64.getEncoder().encodeToString(ReplyRulesTest.pdfA("reply.pdf").content)
        val body = """{"legalBasis":"CRIMINAL_PROCEEDINGS","disclosedFields":["ACCOUNT_BALANCE"],"restricted":true,
            "annotation":"Test reply","toHands":"Test",
            "attachments":[{"fileName":"reply.pdf","mimeType":"application/pdf","contentBase64":"$pdf"}]}"""
        return created(post("/legal-inbox/$receipt/replies", body), "replyId")
    }

    private fun created(response: HttpResponse<String>, id: String): String {
        assertEquals(201, response.statusCode(), response.body())
        return json.readTree(response.body())[id].asText()
    }

    private fun get(path: String): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(URI.create("$api$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun post(path: String, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api$path")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private companion object {
        const val MESSAGE = "920001"
        const val EVIDENCE = "evidence/clearance.zfo"
    }
}
