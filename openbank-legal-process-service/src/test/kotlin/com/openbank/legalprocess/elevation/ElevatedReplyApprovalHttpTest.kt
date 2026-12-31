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
import com.openbank.legalprocess.reply.DisclosureField
import com.openbank.legalprocess.reply.LegalBasis
import com.openbank.legalprocess.reply.PostgresReplyStore
import com.openbank.legalprocess.reply.ReplyActor
import com.openbank.legalprocess.reply.ReplyDraftInput
import com.openbank.legalprocess.reply.ReplyRulesTest
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_OFFICER
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

private const val PERSON = "reply-admin"
private const val PERSON_SUB = "reply-admin-sub"

/**
 * Approving a reply sends it, and a sent reply cannot be recalled. An elevation adds roles, not a
 * second person: whoever drafted a reply never approves it, in whichever capacity either step was
 * taken, and the elevation log shows the attempt.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class ElevatedReplyApprovalHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var replies: PostgresReplyStore

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val pki = TestPki.shared

    @AfterEach
    fun endElevations() {
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute(
                    "UPDATE legal_admin_elevation SET status = 'ENDED', ended_at = now() WHERE status <> 'ENDED'",
                )
            }
        }
    }

    @Test
    @TestSecurity(user = PERSON, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = PERSON_SUB),
            Claim(key = "preferred_username", value = PERSON),
        ],
    )
    fun `an elevated admin cannot approve a reply drafted under the same elevation`() {
        val elevation = elevate()
        val reply = draft()
        assertRefusedAsMaker(reply)
        assertEquals(1L, logged(elevation, "%/legal-inbox/%/replies"), "the draft is logged under the elevation")
        assertEquals(1L, logged(elevation, "%/legal-replies/${reply.id}/approval"), "so is the refused approval")
    }

    @Test
    @TestSecurity(user = PERSON, roles = [ROLE_ADMIN, LEGAL_OFFICER], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = PERSON_SUB),
            Claim(key = "preferred_username", value = PERSON),
        ],
    )
    fun `an elevated admin cannot approve a reply drafted under their own role`() {
        val reply = draft()
        val elevation = elevate()
        assertRefusedAsMaker(reply)
        assertEquals(1L, logged(elevation, "%/legal-replies/${reply.id}/approval"))
    }

    @Test
    @TestSecurity(user = PERSON, roles = [ROLE_ADMIN, LEGAL_APPROVER], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = PERSON_SUB),
            Claim(key = "preferred_username", value = PERSON),
        ],
    )
    fun `a reply drafted under an elevation cannot be approved under the same person's own role`() {
        val elevation = elevate()
        val reply = draft()
        assertEquals(200, post("/admin-elevations/current/end", "").statusCode())
        assertRefusedAsMaker(reply)
        assertEquals(1L, logged(elevation, "%/legal-inbox/%/replies"))
        assertEquals(0L, logged(elevation, "%/legal-replies/${reply.id}/approval"), "no longer elevated")
    }

    @Test
    @TestSecurity(user = PERSON, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = PERSON_SUB),
            Claim(key = "preferred_username", value = PERSON),
        ],
    )
    fun `an elevated admin approves another person's reply and the log names the elevation`() {
        val draft = replies.create(
            receipt(),
            ReplyActor(
                InboxOperator("other-officer", listOf("isds:synthetic-inbox")),
                supervisor = false,
                restrictedClearance = false,
                personSub = "sub-other-officer",
            ),
            ReplyDraftInput(
                LegalBasis.COURT_EXECUTOR,
                setOf(DisclosureField.ACCOUNT_BALANCE),
                false,
                "Sdělení",
                null,
                null,
                null,
                listOf(ReplyRulesTest.pdfA("odpoved.pdf")),
                null,
            ),
            null,
        )
        val elevation = elevate()
        val approved = approve(Reply(draft.replyId, draft.contentSha256))
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals("APPROVED", json.readTree(approved.body())["status"].asText())
        assertEquals(1L, logged(elevation, "%/legal-replies/${draft.replyId}/approval"))
    }

    private data class Reply(val id: UUID, val digest: String)

    private fun assertRefusedAsMaker(reply: Reply) {
        val refused = approve(reply)
        assertEquals(403, refused.statusCode(), refused.body())
        assertEquals("MAKER_IS_CHECKER", json.readTree(refused.body())["refusal"].asText())
        assertEquals(1L, count("SELECT count(*) FROM legal_reply WHERE reply_id = '${reply.id}' AND status = 'DRAFT'"))
    }

    private fun approve(reply: Reply) =
        post("/legal-replies/${reply.id}/approval", """{"expectedVersion":0,"contentSha256":"${reply.digest}"}""")

    private fun draft(): Reply {
        val pdf = Base64.getEncoder().encodeToString(ReplyRulesTest.pdfA("odpoved.pdf").content)
        val body = """{"legalBasis":"COURT_EXECUTOR","disclosedFields":["ACCOUNT_BALANCE"],"restricted":false,
            "annotation":"Sdělení k žádosti","toHands":"JUDr. Test",
            "attachments":[{"fileName":"odpoved.pdf","mimeType":"application/pdf","contentBase64":"$pdf"}]}"""
        val created = post("/legal-inbox/${receipt()}/replies", body)
        assertEquals(201, created.statusCode(), created.body())
        val reply = json.readTree(created.body())
        return Reply(UUID.fromString(reply["replyId"].asText()), reply["contentSha256"].asText())
    }

    private fun elevate(): UUID {
        val body = """{"reason":"Repair a stuck legal reply for issue triage","ticketRef":"#18805",""" +
            """"roles":["$LEGAL_OFFICER","$LEGAL_APPROVER"],"access":"WRITE"}"""
        val response = post("/admin-elevations", body)
        assertEquals(201, response.statusCode(), response.body())
        return UUID.fromString(json.readTree(response.body())["id"].asText())
    }

    private fun logged(elevation: UUID, path: String): Long = count(
        "SELECT count(*) FROM legal_admin_elevation_log WHERE elevation_id = '$elevation' AND event = 'REQUEST' " +
            "AND actor_subject = '$PERSON_SUB' AND path LIKE '$path'",
    )

    /** An imported receipt, triaged by somebody who takes no part in the reply. */
    private fun receipt(): UUID {
        val id = (FIRST_MESSAGE + next.getAndIncrement()).toString()
        val message = pki.sign(TestPki.envelope(id))
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-12-01T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", message)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val verifier = IsdsSignatureVerifier(listOf(pki.ca))
        val inbox = PostgresLegalDeliveryInbox(dataSource)
        val outcome = IsdsImport("synthetic-inbox", downloads, inbox, verifier).importMessage(id)
        val receipt = (outcome as LegalDeliveryOutcome.Received).receiptId
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute(
                    "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, " +
                        "classified_by, classified_by_sub) VALUES ('$receipt', false, ARRAY['COURT_EXECUTOR'], " +
                        "'test', 'intake-person', 'sub-intake-person')",
                )
            }
        }
        return receipt
    }

    private fun post(path: String, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api$path")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun count(sql: String): Long = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(sql).use {
                it.next()
                it.getLong(1)
            }
        }
    }

    private companion object {
        const val FIRST_MESSAGE = 927_000
        val next = AtomicInteger()
    }
}
