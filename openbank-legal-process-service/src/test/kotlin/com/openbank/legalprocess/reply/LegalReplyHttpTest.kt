// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * HTTP behaviour of the reply API, checked against the committed openapi.yaml: every status the
 * service answers must be declared for that operation, and every reply body carries exactly the
 * properties the Reply schema requires.
 */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class LegalReplyHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var store: PostgresReplyStore

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER])
    fun `an officer drafts to the pinned sender, cannot approve, and the draft matches the contract`() {
        val receipt = import()
        val created = send("POST", "/legal-inbox/$receipt/replies", body(), "draftLegalReply")
        assertEquals(201, created.status)
        assertEquals("abc1234", created.body["recipientBox"].asText())
        assertEquals("INBOUND_SENDER", created.body["recipientSource"].asText())
        assertReplySchema(created.body)
        val replyId = created.body["replyId"].asText()
        val approval = """{"expectedVersion":0,"contentSha256":"${created.body["contentSha256"].asText()}"}"""
        assertEquals(403, send("POST", "/legal-replies/$replyId/approval", approval, "approveLegalReply").status)
        assertEquals(200, send("GET", "/legal-inbox/$receipt/replies", null, "listLegalReceiptReplies").status)
        assertEquals(
            200,
            send("GET", "/legal-replies/$replyId/attachments/0", null, "downloadLegalReplyAttachment").status,
        )
        assertEquals(
            404,
            send("GET", "/legal-replies/$replyId/attachments/5", null, "downloadLegalReplyAttachment").status,
        )
    }

    @Test
    @TestSecurity(user = "officer-subject", roles = [LEGAL_OFFICER])
    fun `an officer cannot type a recipient, exceed the scope, or file a restricted reply without clearance`() {
        val receipt = import()
        val override = body(extra = ""","recipientOverride":{"databoxId":"zzz9999","reason":"x"}""")
        val typed = send("POST", "/legal-inbox/$receipt/replies", override, "draftLegalReply")
        assertEquals(400, typed.status)
        assertEquals("RECIPIENT_UNPINNED", typed.body["refusal"].asText())
        val scope =
            send("POST", "/legal-inbox/$receipt/replies", body(fields = "\"SAFE_DEPOSIT_BOX\""), "draftLegalReply")
        assertEquals("SCOPE_EXCEEDED", scope.body["refusal"].asText())
        val police = import(restricted = true)
        val restricted = send(
            "POST",
            "/legal-inbox/$police/replies",
            body(basis = "CRIMINAL_PROCEEDINGS", restricted = true),
            "draftLegalReply",
        )
        assertEquals(403, restricted.status)
        assertEquals("RESTRICTED_CLEARANCE", restricted.body["refusal"].asText())
        // The maker cannot downgrade the police request to an unrestricted executor answer.
        val downgrade = send("POST", "/legal-inbox/$police/replies", body(), "draftLegalReply")
        assertEquals("BASIS_NOT_ALLOWED", downgrade.body["refusal"].asText())
        // additionalProperties: false: an unknown field is refused, not ignored.
        val unknown = body(extra = ""","restrictedOverride":false""")
        assertEquals(400, send("POST", "/legal-inbox/$receipt/replies", unknown, "draftLegalReply").status)
        // Untriaged receipts fail closed; an officer cannot triage.
        val untriaged = import(classify = false)
        val closed = send("POST", "/legal-inbox/$untriaged/replies", body(), "draftLegalReply")
        assertEquals("UNCLASSIFIED", closed.body["refusal"].asText())
        assertEquals(403, send("POST", "/legal-inbox/$untriaged/classification", TRIAGE, "classifyLegalReceipt").status)
        assertEquals(0L, count("SELECT count(*) FROM legal_reply WHERE receipt_id = ?", receipt))
    }

    @Test
    @TestSecurity(user = "approver-subject", roles = [LEGAL_APPROVER])
    fun `an approver approves another person's draft once, and cannot see restricted replies`() {
        val receipt = import()
        val draft = draftAs("officer-subject", receipt)
        val secret =
            draftAs("cleared-officer", import(restricted = true), LegalBasis.CRIMINAL_PROCEEDINGS, cleared = true)
        val stale =
            send(
                "POST",
                "/legal-replies/${draft.replyId}/approval",
                """{"expectedVersion":0,"contentSha256":"${"0".repeat(64)}"}""",
                "approveLegalReply",
            )
        assertEquals(409, stale.status)
        assertEquals("CONTENT_CHANGED", stale.body["refusal"].asText())
        val ok = send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply")
        assertEquals(200, ok.status)
        assertEquals("APPROVED", ok.body["status"].asText())
        assertEquals(
            409,
            send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply").status,
        )
        assertEquals(404, send("GET", "/legal-replies/${secret.replyId}", null, "readLegalReply").status)
        val queue = send("GET", "/legal-replies", null, "listOpenLegalReplies")
        assertEquals(200, queue.status)
        assertTrue(queue.body["items"].none { it["replyId"].asText() == secret.replyId.toString() })
        assertEquals(1L, count("SELECT count(*) FROM legal_reply_outbox WHERE reply_id = ?", draft.replyId))
    }

    @Test
    @TestSecurity(user = "dual-role-subject", roles = [LEGAL_OFFICER, LEGAL_APPROVER])
    fun `holding both roles does not let a maker approve their own draft`() {
        val receipt = import()
        val created = send("POST", "/legal-inbox/$receipt/replies", body(), "draftLegalReply")
        val approval = """{"expectedVersion":0,"contentSha256":"${created.body["contentSha256"].asText()}"}"""
        val refused =
            send("POST", "/legal-replies/${created.body["replyId"].asText()}/approval", approval, "approveLegalReply")
        assertEquals(403, refused.status)
        assertEquals("MAKER_IS_CHECKER", refused.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [LEGAL_APPROVER])
    fun `a machine identity holding the approver role cannot approve`() {
        val draft = draftAs("officer-subject", import())
        val refused = send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply")
        assertEquals(403, refused.status)
        assertEquals("MACHINE_PRINCIPAL", refused.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE])
    fun `intake staff and non-legal roles never reach replies`() {
        val receipt = import()
        assertEquals(403, send("GET", "/legal-replies", null, "listOpenLegalReplies").status)
        assertEquals(403, send("POST", "/legal-inbox/$receipt/replies", body(), "draftLegalReply").status)
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE])
    fun `intake triages a receipt and cannot lower a restricted one`() {
        val receipt = import(classify = false)
        val triaged = send("POST", "/legal-inbox/$receipt/classification", TRIAGE, "classifyLegalReceipt")
        assertEquals(201, triaged.status)
        assertEquals("intake-subject", triaged.body["classifiedBy"].asText())
        val invalid = """{"restricted":false,"allowedBases":["CRIMINAL_PROCEEDINGS"],"reason":"police"}"""
        assertEquals(400, send("POST", "/legal-inbox/$receipt/classification", invalid, "classifyLegalReceipt").status)
        val extra = TRIAGE.dropLast(1) + ""","classifiedBy":"someone-else"}"""
        assertEquals(400, send("POST", "/legal-inbox/$receipt/classification", extra, "classifyLegalReceipt").status)
        assertEquals(
            listOf("CLASSIFY"),
            rows(
                "SELECT action FROM legal_inbox_audit WHERE receipt_id = ? AND actor_subject = 'intake-subject'",
                receipt,
            ),
        )
    }

    @Test
    @TestSecurity(user = "admin-subject", roles = ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_AUDITOR", "ROLE_COMPLIANCE"])
    fun `admin operator auditor and compliance are refused`() {
        assertEquals(403, send("GET", "/legal-replies", null, "listOpenLegalReplies").status)
    }

    // ----------------------------------------------------------------------------------------

    private data class Answer(val status: Int, val body: JsonNode)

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
        val declared = CONTRACT.getValue(operationId)
        assertTrue(
            response.statusCode().toString() in declared,
            "$operationId answered ${response.statusCode()}, undeclared in openapi.yaml",
        )
        val text = response.body().decodeToString()
        val body = if (text.startsWith("{") || text.startsWith("[")) json.readTree(text) else json.nullNode()
        return Answer(response.statusCode(), body)
    }

    private fun assertReplySchema(reply: JsonNode) {
        val names = reply.fieldNames().asSequence().toSet()
        assertEquals(REPLY_REQUIRED, names, "Reply body and openapi Reply schema disagree")
    }

    private fun body(
        basis: String = "COURT_EXECUTOR",
        fields: String = "\"ACCOUNT_BALANCE\"",
        restricted: Boolean = false,
        extra: String = "",
    ): String {
        val pdf = Base64.getEncoder().encodeToString(ReplyRulesTest.pdfA("odpoved.pdf").content)
        return """{"legalBasis":"$basis","disclosedFields":[$fields],"restricted":$restricted,
            "annotation":"Sdělení k žádosti","toHands":"JUDr. Test",
            "attachments":[{"fileName":"odpoved.pdf","mimeType":"application/pdf","contentBase64":"$pdf"}]$extra}"""
    }

    private fun approval(reply: ReplyView) =
        """{"expectedVersion":${reply.version},"contentSha256":"${reply.contentSha256}"}"""

    private fun draftAs(
        subject: String,
        receipt: UUID,
        basis: LegalBasis = LegalBasis.COURT_EXECUTOR,
        cleared: Boolean = false,
    ): ReplyView = store.create(
        receipt,
        ReplyActor(
            InboxOperator(subject, listOf("isds:synthetic-inbox")),
            supervisor = false,
            restrictedClearance = cleared,
        ),
        ReplyDraftInput(
            basis,
            setOf(DisclosureField.ACCOUNT_BALANCE),
            basis.restricted,
            "Sdělení",
            null,
            null,
            null,
            listOf(ReplyRulesTest.pdfA("odpoved.pdf")),
            null,
        ),
        null,
    )

    private fun import(classify: Boolean = true, restricted: Boolean = false): UUID {
        val id = SEQUENCE.incrementAndGet().toString()
        val source = pki.sign(TestPki.envelope(id))
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-12-01T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint ==
                "dz"
            ) {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val outcome = IsdsImport(
            "synthetic-inbox",
            downloads,
            PostgresLegalDeliveryInbox(dataSource),
            verifier,
        ).importMessage(id)
        val receiptId = (outcome as LegalDeliveryOutcome.Received).receiptId
        if (classify) {
            store.classify(
                receiptId,
                ReplyActor(InboxOperator("intake-subject", listOf("isds:synthetic-inbox")), false, true),
                restricted,
                if (restricted) setOf(LegalBasis.CRIMINAL_PROCEEDINGS) else setOf(LegalBasis.COURT_EXECUTOR),
                "synthetic triage",
            )
        }
        return receiptId
    }

    private fun count(sql: String, id: UUID): Long = dataSource.connection.use { c ->
        c.prepareStatement(sql).use {
            it.setObject(1, id)
            it.executeQuery().use { r ->
                r.next()
                r.getLong(1)
            }
        }
    }

    private fun rows(sql: String, id: UUID): List<String> = dataSource.connection.use { c ->
        c.prepareStatement(sql).use {
            it.setObject(1, id)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    private companion object {
        const val TRIAGE = """{"restricted":false,"allowedBases":["COURT_EXECUTOR"],"reason":"executor request"}"""
        val SEQUENCE = AtomicInteger(800)

        @Suppress("UNCHECKED_CAST")
        val SPEC: Map<String, Any> = LegalReplyHttpTest::class.java.getResourceAsStream("/openapi.yaml")!!
            .use { Yaml().load(it) as Map<String, Any> }

        /** operationId -> declared response codes, read from the committed spec. */
        @Suppress("UNCHECKED_CAST")
        val CONTRACT: Map<String, Set<String>> = (SPEC["paths"] as Map<String, Map<String, Any>>).values
            .flatMap { item -> item.filterKeys { it in setOf("get", "post") }.values }
            .map { it as Map<String, Any> }
            .associate { op -> op["operationId"] as String to (op["responses"] as Map<String, Any>).keys.toSet() }

        @Suppress("UNCHECKED_CAST")
        val REPLY_REQUIRED: Set<String> =
            (((SPEC["components"] as Map<String, Any>)["schemas"] as Map<String, Any>)["Reply"] as Map<String, Any>)
                .let { (it["required"] as List<String>).toSet() }
    }
}
