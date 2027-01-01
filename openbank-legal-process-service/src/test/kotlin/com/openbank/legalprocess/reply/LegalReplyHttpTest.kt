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
import com.openbank.legalprocess.isds.IsdsOutbound
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.LocalDate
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
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-officer-subject"),
            Claim(key = "preferred_username", value = "officer-subject"),
        ],
    )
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
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-officer-subject"),
            Claim(key = "preferred_username", value = "officer-subject"),
        ],
    )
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
        // Any refusal other than 404 would tell the officer that a restricted receipt exists.
        assertEquals(404, restricted.status)
        // The maker cannot downgrade the police request to an unrestricted executor answer either.
        val downgrade = send("POST", "/legal-inbox/$police/replies", body(), "draftLegalReply")
        assertEquals(404, downgrade.status)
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
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-approver-subject"),
            Claim(key = "preferred_username", value = "approver-subject"),
        ],
    )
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
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-dual-role-subject"),
            Claim(key = "preferred_username", value = "dual-role-subject"),
        ],
    )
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
    @TestSecurity(user = "renamed-officer", roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-officer-subject"),
            Claim(key = "preferred_username", value = "renamed-officer"),
        ],
    )
    fun `the maker is recognised by the token sub when the username has changed`() {
        val draft = draftAs("officer-subject", import())
        val refused = send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply")
        assertEquals(403, refused.status)
        assertEquals("MAKER_IS_CHECKER", refused.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "approver-subject", roles = [LEGAL_APPROVER])
    fun `an approver whose token carries no sub is refused`() {
        val draft = draftAs("officer-subject", import())
        val refused = send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply")
        assertEquals(403, refused.status)
        assertEquals("MACHINE_PRINCIPAL", refused.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(
                key = "sub",
                value = "sub-service-account-openbank-services",
            ),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
        ],
    )
    fun `a machine identity holding the approver role cannot approve`() {
        val draft = draftAs("officer-subject", import())
        val refused = send("POST", "/legal-replies/${draft.replyId}/approval", approval(draft), "approveLegalReply")
        assertEquals(403, refused.status)
        assertEquals("MACHINE_PRINCIPAL", refused.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-intake-subject"),
            Claim(key = "preferred_username", value = "intake-subject"),
        ],
    )
    fun `intake staff and non-legal roles never reach replies`() {
        val receipt = import()
        assertEquals(403, send("GET", "/legal-replies", null, "listOpenLegalReplies").status)
        assertEquals(403, send("POST", "/legal-inbox/$receipt/replies", body(), "draftLegalReply").status)
    }

    @Test
    @TestSecurity(user = "intake-subject", roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-intake-subject"),
            Claim(key = "preferred_username", value = "intake-subject"),
        ],
    )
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
    @TestSecurity(user = "supervisor-subject", roles = [LEGAL_SUPERVISOR])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-supervisor-subject"),
            Claim(key = "preferred_username", value = "supervisor-subject"),
        ],
    )
    fun `a reply whose send failed shows SEND_FAILED over REST and a supervisor requeues it with a reason`() {
        val draft = draftAs("officer-subject", import())
        store.approve(draft.replyId, approverActor(), draft.version, draft.contentSha256)
        parkAndSettle(draft.replyId)

        val read = send("GET", "/legal-replies/${draft.replyId}", null, "readLegalReply")
        assertEquals(200, read.status)
        assertEquals("SEND_FAILED", read.body["status"].asText())
        assertTrue(!read.body["sendFailedAt"].isNull)
        assertReplySchema(read.body)
        val queue = send("GET", "/legal-replies", null, "listOpenLegalReplies")
        assertTrue(
            queue.body["items"].any {
                it["replyId"].asText() == draft.replyId.toString() && it["status"].asText() == "SEND_FAILED"
            },
            "a SEND_FAILED reply is missing from the open-reply queue",
        )

        val version = read.body["version"].asInt()
        val blank = send("POST", "/legal-replies/${draft.replyId}/requeue", requeue(version, " "), "requeueLegalReply")
        assertEquals(400, blank.status)
        assertEquals("REQUEUE_REASON_MISSING", blank.body["refusal"].asText())
        val stale = send("POST", "/legal-replies/${draft.replyId}/requeue", requeue(version + 7), "requeueLegalReply")
        assertEquals(409, stale.status)
        assertEquals("VERSION_CONFLICT", stale.body["refusal"].asText())

        val ok = send("POST", "/legal-replies/${draft.replyId}/requeue", requeue(version), "requeueLegalReply")
        assertEquals(200, ok.status)
        assertEquals("APPROVED", ok.body["status"].asText())
        assertReplySchema(ok.body)
        assertEquals(
            listOf("PENDING", "0"),
            rows("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", draft.replyId) +
                rows("SELECT attempts::text FROM legal_reply_outbox WHERE reply_id = ?", draft.replyId),
        )
        assertEquals(
            listOf("supervisor-subject|ISDS outage resolved"),
            rows(
                "SELECT actor_subject || '|' || reason FROM legal_reply_requeue WHERE reply_id = ?",
                draft.replyId,
            ),
        )
        assertTrue("REQUEUE" in rows("SELECT action FROM legal_reply_audit WHERE reply_id = ?", draft.replyId))
        val again = send("POST", "/legal-replies/${draft.replyId}/requeue", requeue(version + 1), "requeueLegalReply")
        assertEquals(409, again.status)
        assertEquals("NOT_SEND_FAILED", again.body["refusal"].asText())
    }

    @Test
    @TestSecurity(user = "approver-subject", roles = [LEGAL_OFFICER, LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-approver-subject"),
            Claim(key = "preferred_username", value = "approver-subject"),
        ],
    )
    fun `only a supervisor may requeue a SEND_FAILED reply`() {
        val draft = draftAs("officer-subject", import())
        store.approve(draft.replyId, approverActor("other-approver"), draft.version, draft.contentSha256)
        parkAndSettle(draft.replyId)
        val refused = send("POST", "/legal-replies/${draft.replyId}/requeue", requeue(2), "requeueLegalReply")
        assertEquals(403, refused.status)
        assertEquals(
            1L,
            count("SELECT count(*) FROM legal_reply WHERE reply_id = ? AND status = 'SEND_FAILED'", draft.replyId),
        )
    }

    @Test
    @TestSecurity(user = "admin-subject", roles = ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_AUDITOR", "ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "sub-admin-subject"),
            Claim(key = "preferred_username", value = "admin-subject"),
        ],
    )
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

    private fun requeue(version: Int, reason: String = "ISDS outage resolved") =
        """{"expectedVersion":$version,"reason":"$reason"}"""

    private fun approverActor(subject: String = "approver-subject") = ReplyActor(
        InboxOperator(subject, listOf("isds:synthetic-inbox")),
        supervisor = false,
        restrictedClearance = false,
        personSub = "sub-$subject",
    )

    /** Drives the real outbox to FAILED and lets the real sender settle it against an ISDS holding no copy. */
    private fun parkAndSettle(replyId: UUID) {
        // Exactly what recordFailure leaves after the last allowed attempt.
        dataSource.connection.use { c ->
            c.prepareStatement(
                "UPDATE legal_reply_outbox SET state = 'FAILED', attempts = 8, last_failure_kind = 'TRANSPORT', " +
                    "lease_holder = NULL, lease_expires_at = NULL WHERE reply_id = ? AND state = 'PENDING'",
            ).use {
                it.setObject(1, replyId)
                assertEquals(1, it.executeUpdate())
            }
        }
        val outbox = PostgresReplyOutbox(dataSource, "isds:synthetic-inbox")
        val nobodyHasIt = object : IsdsOutbound {
            override fun createMessage(request: ByteArray): String = error("must not send")

            override fun sentMessageBySenderIdent(from: Instant, to: Instant, senderIdent: String): String? = null

            override fun signedSentMessage(messageId: String): ByteArray = error("unused")

            override fun deliveryInfo(messageId: String): ByteArray = error("unused")
        }
        val unusedStore = object : com.openbank.legalprocess.worm.EvidenceObjectStore {
            override val storageEnforcedImmutability = true

            override fun put(key: String, bytes: ByteArray, retainUntil: LocalDate) = error("unused")

            override fun get(key: String, expectedSha256: String): ByteArray? = null
        }
        ReplySendWorker(
            outbox,
            nobodyHasIt,
            unusedStore,
            com.openbank.legalprocess.worm.EvidenceBackend.POSTGRES,
            verifier,
            ReplyMetrics(null),
            10,
            "legal-reply-10y",
        ).settleParked(50)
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
            personSub = "sub-$subject",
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
                ReplyActor(
                    InboxOperator("intake-subject", listOf("isds:synthetic-inbox")),
                    supervisor = false,
                    restrictedClearance = true,
                    personSub = "sub-intake-subject",
                ),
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
