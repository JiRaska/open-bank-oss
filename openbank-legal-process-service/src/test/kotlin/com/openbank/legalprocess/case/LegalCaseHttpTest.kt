// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class LegalCaseHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var settings: ReplySettings

    @TestHTTPResource("/api/v1/legal-cases")
    lateinit var url: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    @BeforeEach
    fun seedEvidence() {
        listOf("evidence/first.zfo", "evidence/second.zfo").forEach {
            settings.evidence.put(it, EVIDENCE_BYTES, LocalDate.now().plusYears(1))
        }
    }

    @Test
    @TestSecurity(user = "case-workflow", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(key = "sub", value = "human-subject"), Claim(key = "preferred_username", value = "case-workflow"),
        ],
    )
    fun `real routes create assign revise read and timeline with transactional audit`() {
        val createdResponse = post("", createBody(reference = "HTTP-WORKFLOW"))
        assertEquals(201, createdResponse.statusCode(), createdResponse.body())
        assertEquals("no-store", createdResponse.headers().firstValue("Cache-Control").orElse(null))
        val created = tree(createdResponse)
        val caseId = created.required("caseId").asText()
        val instrument = created.required("instruments").single()
        val instrumentId = instrument.required("instrumentId").asText()
        assertEquals("REVIEW_REQUIRED", instrument.required("verification").required("status").asText())
        assertFalse(instrument.required("snapshot").has("verificationStatus"))
        assertEquals("CZ", instrument.required("snapshot").required("jurisdiction").asText())
        assertFalse(createdResponse.body().contains("VERIFIED\""))
        assertFalse(createdResponse.body().contains("appliedAt"))

        assertEquals(200, get("/$caseId").statusCode())
        assertEquals(200, get("").statusCode())
        val assigned = post("/$caseId/assignment", """{"expectedRevision":1,"assignee":"legal-team"}""")
        assertEquals(200, assigned.statusCode(), assigned.body())
        assertEquals(2, tree(assigned).required("revision").asInt())

        val revision = post(
            "/$caseId/instruments/$instrumentId/revisions",
            """{"expectedRevision":1,"instrument":${instrumentBody(evidenceReference = "evidence/second.zfo")}}""",
        )
        assertEquals(200, revision.statusCode(), revision.body())
        assertEquals(2, tree(revision).required("revision").asInt())
        val timeline = get("/$caseId/timeline")
        assertEquals(200, timeline.statusCode())
        assertEquals(2, tree(timeline).required("caseRevisions").size())
        assertEquals(2, tree(timeline).required("instrumentRevisions").size())
        assertTrue(
            tree(timeline).required("instrumentRevisions").all {
                it.required("verification").required("status").asText() ==
                    "REVIEW_REQUIRED"
            },
        )

        val actions = audit(caseId)
        assertTrue(
            actions.containsAll(listOf("CREATE", "READ_DETAIL", "ASSIGN", "REVISE_INSTRUMENT", "READ_TIMELINE")),
            actions.toString(),
        )
        assertTrue(accessAudits("case-workflow").contains("LIST"))
    }

    @Test
    @TestSecurity(user = "case-evidence", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "human-subject"),
            Claim(key = "preferred_username", value = "case-evidence"),
        ],
    )
    fun `create and revise reject absent and foreign evidence bytes as client errors`() {
        settings.evidence.put("evidence/foreign.zfo", byteArrayOf(9, 8, 7), LocalDate.now().plusYears(1))
        listOf("evidence/absent.zfo", "evidence/foreign.zfo").forEachIndexed { index, reference ->
            val response = post("", createBody(reference = "EVIDENCE-$index", evidenceReference = reference))
            assertEquals(400, response.statusCode(), response.body())
        }

        val created = tree(post("", createBody(reference = "EVIDENCE-VALID")))
        val caseId = created.required("caseId").asText()
        val instrumentId = created.required("instruments").single().required("instrumentId").asText()
        listOf("evidence/absent.zfo", "evidence/foreign.zfo").forEach { reference ->
            val response = post(
                "/$caseId/instruments/$instrumentId/revisions",
                """{"expectedRevision":1,"instrument":${instrumentBody(evidenceReference = reference)}}""",
            )
            assertEquals(400, response.statusCode(), response.body())
        }
        assertEquals(1, tree(get("/$caseId")).required("revision").asInt())
    }

    @Test
    @TestSecurity(user = "case-strict", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(key = "sub", value = "human-subject"), Claim(key = "preferred_username", value = "case-strict"),
        ],
    )
    fun `strict DTO rejects unknown top-level and nested fields and unsupported kinds`() {
        val topLevelUnknown = createBody(reference = "STRICT-2").removeSuffix("}") + ""","unknown":true}"""
        assertEquals(400, post("", topLevelUnknown).statusCode())
        val nestedUnknown = createBody(
            reference = "STRICT-3",
        ).replace("\"kind\":\"ENFORCEMENT\"", "\"kind\":\"ENFORCEMENT\",\"unknown\":true")
        assertEquals(400, post("", nestedUnknown).statusCode())
        listOf("ESTATE", "CRIMINAL_SEIZURE", "UNKNOWN").forEach { kind ->
            assertEquals(400, post("", createBody(reference = "KIND-$kind", kind = kind)).statusCode())
        }
    }

    @Test
    @TestSecurity(user = "case-timestamps", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "sub",
                value = "human-subject",
            ),
            Claim(key = "preferred_username", value = "case-timestamps"),
        ],
    )
    fun `insolvency requires publishedAt and never accepts servedAt instead`() {
        val valid = createBody(reference = "INSOLVENCY-1", kind = "INSOLVENCY")
        assertEquals(201, post("", valid).statusCode(), valid)
        val servedInstead = valid
            .replace("\"servedAt\":null", "\"servedAt\":\"2026-12-02T09:00:00Z\"")
            .replace("\"publishedAt\":\"2026-12-02T09:00:00Z\"", "\"publishedAt\":null")
        assertEquals(400, post("", servedInstead.replace("INSOLVENCY-1", "INSOLVENCY-2")).statusCode())
    }

    @Test
    @TestSecurity(user = "case-omitted-instants", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "human-subject"),
            Claim(key = "preferred_username", value = "case-omitted-instants"),
        ],
    )
    fun `omitted nullable instants deserialize and kind validation still rejects missing required instant`() {
        val enforcement = json.readTree(createBody(reference = "OMITTED-ENFORCEMENT"))
        (enforcement.required("instrument") as ObjectNode).remove("publishedAt")
        assertEquals(201, post("", enforcement.toString()).statusCode(), enforcement.toString())

        val insolvency = json.readTree(createBody(reference = "OMITTED-INSOLVENCY", kind = "INSOLVENCY"))
        (insolvency.required("instrument") as ObjectNode).remove("servedAt")
        assertEquals(201, post("", insolvency.toString()).statusCode(), insolvency.toString())

        val invalidEnforcement = json.readTree(createBody(reference = "OMITTED-INVALID-ENFORCEMENT"))
        (invalidEnforcement.required("instrument") as ObjectNode).remove("servedAt")
        assertEquals(400, post("", invalidEnforcement.toString()).statusCode(), invalidEnforcement.toString())

        val invalidInsolvency = json.readTree(
            createBody(reference = "OMITTED-INVALID-INSOLVENCY", kind = "INSOLVENCY"),
        )
        (invalidInsolvency.required("instrument") as ObjectNode).remove("publishedAt")
        assertEquals(400, post("", invalidInsolvency.toString()).statusCode(), invalidInsolvency.toString())
    }

    @Test
    @TestSecurity(user = "case-conflict", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(key = "sub", value = "human-subject"), Claim(key = "preferred_username", value = "case-conflict"),
        ],
    )
    fun `optimistic conflicts roll back and identical revision replay is idempotent`() {
        val created = tree(post("", createBody(reference = "CONFLICT-1")))
        val caseId = created.required("caseId").asText()
        val first = """{"expectedRevision":1,"assignee":"team-a"}"""
        assertEquals(200, post("/$caseId/assignment", first).statusCode())
        assertEquals(200, post("/$caseId/assignment", first).statusCode())
        assertEquals(409, post("/$caseId/assignment", """{"expectedRevision":1,"assignee":"team-b"}""").statusCode())
        assertEquals(409, post("/$caseId/assignment", """{"expectedRevision":0,"assignee":"team-a"}""").statusCode())
        assertEquals(2, count("SELECT count(*) FROM legal_case_revision WHERE case_id = ?", UUID.fromString(caseId)))
    }

    @Test
    @TestSecurity(user = "case-restricted", roles = [LEGAL_OFFICER, "legal:restricted"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "sub",
                value = "human-subject",
            ),
            Claim(key = "preferred_username", value = "case-restricted"),
        ],
    )
    fun `restricted clearance permits explicit access and every read is no-store`() {
        val created = tree(post("", createBody(reference = "RESTRICTED-HTTP", restricted = true)))
        val caseId = created.required("caseId").asText()
        listOf("/$caseId", "/$caseId/timeline", "").forEach { path ->
            val response = get(path)
            assertEquals(200, response.statusCode())
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        }
    }

    @Test
    @TestSecurity(user = "case-uncleared", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(key = "sub", value = "human-subject"), Claim(key = "preferred_username", value = "case-uncleared"),
        ],
    )
    fun `restricted denial is indistinguishable from absence and creates no identifying audit`() {
        val created = tree(post("", createBody(reference = "RESTRICTED-HIDDEN", restricted = true)))
        val caseId = created.required("caseId").asText()
        val missing = UUID.randomUUID()
        val hiddenDetail = get("/$caseId")
        val missingDetail = get("/$missing")
        assertEquals(missingDetail.statusCode(), hiddenDetail.statusCode())
        assertEquals(404, hiddenDetail.statusCode())
        assertEquals(missingDetail.body(), hiddenDetail.body())
        assertEquals(hiddenDetail.statusCode(), get("/$caseId/timeline").statusCode())
        assertFalse(get("").body().contains(caseId))
        assertEquals(
            0,
            count(
                "SELECT count(*) FROM legal_case_audit WHERE case_id = ? AND action IN ('READ_DETAIL', 'READ_TIMELINE')",
                UUID.fromString(caseId),
            ),
        )
    }

    @Test
    @TestSecurity(user = "case-admin", roles = ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_AUDITOR"])
    fun `admin operator and auditor roles have no legal-case access`() {
        assertEquals(403, get("").statusCode())
        assertEquals(403, post("", createBody(reference = "ADMIN-DENIED")).statusCode())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = [LEGAL_OFFICER, "ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "client_id", value = "openbank-services"),
            Claim(key = "sub", value = "service-account-openbank-services"),
        ],
    )
    fun `machine identity with a legal role cannot write cases`() {
        assertEquals(403, post("", createBody(reference = "MACHINE-DENIED")).statusCode())
        assertEquals(0, count("SELECT count(*) FROM legal_case WHERE reference = 'MACHINE-DENIED'"))
    }

    @Test
    @TestSecurity(user = "case-supervisor", roles = [LEGAL_SUPERVISOR])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "client_id",
                value = "openbank-admin-ui",
            ),
            Claim(
                key = "sub",
                value = "human-subject",
            ),
            Claim(key = "preferred_username", value = "case-supervisor"),
        ],
    )
    fun `unknown case and instrument paths return the documented absence`() {
        val id = UUID.randomUUID()
        assertEquals(404, get("/$id").statusCode())
        assertEquals(404, post("/$id/assignment", """{"expectedRevision":1,"assignee":"team"}""").statusCode())
        assertEquals(
            404,
            post(
                "/$id/instruments/$id/revisions",
                """{"expectedRevision":1,"instrument":${instrumentBody()}}""",
            ).statusCode(),
        )
    }

    @Test
    @TestSecurity(user = "case-inbox-evidence", roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "human-subject"),
            Claim(key = "preferred_username", value = "case-inbox-evidence"),
        ],
    )
    fun `case links an unsent receipt and hides it after restricted classification`() {
        val (receipt, messageDigest) = recordReceipt("synthetic-inbox", "600101")
        val (hidden, hiddenDigest) = recordReceipt("other-mailbox", "600102")

        assertEquals(404, post("", receiptCaseBody("HIDDEN-EVIDENCE", hidden)).statusCode())
        val hiddenByReference =
            json.readTree(createBody("HIDDEN-KEY", evidenceReference = "inbound/$hidden/message.zfo")) as ObjectNode
        (hiddenByReference.required("instrument") as ObjectNode).put("evidenceDigest", hiddenDigest)
        assertEquals(404, post("", hiddenByReference.toString()).statusCode())

        val wrongDigest = createBody("INBOX-BAD-DIGEST", evidenceReference = caseReceiptEvidenceReference(receipt))
        assertEquals(400, post("", wrongDigest).statusCode())
        val mixedSources = json.readTree(receiptCaseBody("MIXED-EVIDENCE", receipt)) as ObjectNode
        (mixedSources.required("instrument") as ObjectNode).put("evidenceDigest", messageDigest)
        assertEquals(400, post("", mixedSources.toString()).statusCode())

        val response = post("", receiptCaseBody("INBOX-EVIDENCE", receipt))
        assertEquals(201, response.statusCode(), response.body())
        val created = tree(response)
        val caseId = created.required("caseId").asText()
        val instrument = created.required("instruments").single()
        val instrumentId = instrument.required("instrumentId").asText()
        val snapshot = instrument.required("snapshot")
        assertEquals(caseReceiptEvidenceReference(receipt), snapshot.required("evidenceReference").asText())
        assertEquals(messageDigest, snapshot.required("evidenceDigest").asText())
        assertEquals("REVIEW_REQUIRED", instrument.at("/verification/status").asText())
        assertEquals(200, get("/$caseId").statusCode())

        val nextSnapshot = receiptSnapshot(receipt)
        val path = "/$caseId/instruments/$instrumentId/revisions"
        val revision = post(path, """{"expectedRevision":1,"instrument":$nextSnapshot}""")
        assertEquals(200, revision.statusCode(), revision.body())
        assertEquals(messageDigest, tree(revision).at("/snapshot/evidenceDigest").asText())
        assertTrue(audit(caseId).containsAll(listOf("CREATE", "REVISE_INSTRUMENT")))

        classifyRestricted(receipt)
        assertEquals(404, post("", receiptCaseBody("RESTRICTED-EVIDENCE", receipt)).statusCode())
        assertEquals(404, get("/$caseId").statusCode())
        assertEquals(404, get("/$caseId/timeline").statusCode())
        assertFalse(tree(get("")).required("items").any { it.required("caseId").asText() == caseId })
    }

    @Test
    @TestSecurity(user = "case-inbox-cleared", roles = [LEGAL_OFFICER, "legal:restricted"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "human-subject"),
            Claim(key = "preferred_username", value = "case-inbox-cleared"),
        ],
    )
    fun `a cleared operator must link a restricted receipt to a restricted case`() {
        val (receipt, digest) = recordReceipt("synthetic-inbox", "600103")
        classifyRestricted(receipt)
        assertEquals(403, post("", receiptCaseBody("WRONG-CASE-CLASS", receipt)).statusCode())
        val response = post("", receiptCaseBody("RESTRICTED-INBOX-EVIDENCE", receipt, restricted = true))
        assertEquals(201, response.statusCode(), response.body())
        assertTrue(tree(response).required("restricted").asBoolean())
        assertEquals(digest, tree(response).at("/instruments/0/snapshot/evidenceDigest").asText())
    }

    private fun recordReceipt(mailbox: String, messageId: String): Pair<UUID, String> {
        val pki = TestPki.shared
        val message = pki.sign(TestPki.envelope(messageId))
        val delivery = pki.sign(TestPki.deliveryXml(messageId, 4, "2026-03-02T10:00:00+01:00", null))
        val verifier = IsdsSignatureVerifier(listOf(pki.ca))
        val evidence = IsdsImport.evidence(verifier, messageId, message, delivery)
        val imported = PostgresLegalDeliveryInbox(dataSource).record(mailbox, messageId, evidence)
        return (imported as LegalDeliveryOutcome.Received).receiptId to sha256Hex(message)
    }

    private fun classifyRestricted(receiptId: UUID) {
        dataSource.connection.use { db ->
            db.prepareStatement(
                """
                INSERT INTO legal_receipt_classification
                    (receipt_id, restricted, allowed_bases, reason, classified_by)
                VALUES (?, true, ARRAY['CRIMINAL_PROCEEDINGS'], 'synthetic classification', 'test-intake')
                """.trimIndent(),
            ).use { sql ->
                sql.setObject(1, receiptId)
                assertEquals(1, sql.executeUpdate())
            }
        }
    }

    private fun receiptCaseBody(reference: String, receiptId: UUID, restricted: Boolean = false): String =
        """{"reference":"$reference","restricted":$restricted,"instrument":${receiptSnapshot(receiptId)}}"""

    private fun receiptSnapshot(receiptId: UUID): ObjectNode = (json.readTree(instrumentBody()) as ObjectNode).apply {
        remove(listOf("evidenceReference", "evidenceDigest"))
        put("evidenceReceiptId", receiptId.toString())
    }

    private fun createBody(
        reference: String,
        kind: String = "ENFORCEMENT",
        restricted: Boolean = false,
        evidenceReference: String = "evidence/first.zfo",
    ) = """{"reference":"$reference","restricted":$restricted,"instrument":${instrumentBody(
        kind,
        evidenceReference,
    )}}"""

    private fun instrumentBody(kind: String = "ENFORCEMENT", evidenceReference: String = "evidence/first.zfo") =
        """
        {
          "kind":"$kind",
          "jurisdiction":"CZ",
          "subjectPartyId":"${Ids.randomId()}",
          "issuedAt":"2026-12-01T08:00:00Z",
          "servedAt":${if (kind == "INSOLVENCY") "null" else "\"2026-12-02T09:00:00Z\""},
          "publishedAt":${if (kind == "INSOLVENCY") "\"2026-12-02T09:00:00Z\"" else "null"},
          "triggerAt":"2026-12-02T09:00:00Z",
          "knownAt":"2026-12-03T10:00:00Z",
          "authorityReference":"EX-2026-1",
          "evidenceReference":"$evidenceReference",
          "evidenceDigest":"${sha256Hex(EVIDENCE_BYTES)}",
          "packRevision":"cz-2026.1",
          "reviewData":{"authorityReference":"EX-2026-1","requestedScope":"ACCOUNT_BALANCE"}
        }
        """.trimIndent()

    private fun get(path: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$url$path")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun post(path: String, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$url$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun tree(response: HttpResponse<String>): JsonNode {
        assertTrue(response.statusCode() in 200..299, response.body())
        return json.readTree(response.body())
    }

    private fun audit(caseId: String): List<String> = dataSource.connection.use { db ->
        db.prepareStatement("SELECT action FROM legal_case_audit WHERE case_id = ? ORDER BY id").use { sql ->
            sql.setObject(1, UUID.fromString(caseId))
            sql.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun accessAudits(subject: String): List<String> = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT action FROM legal_case_audit WHERE actor_subject = ? AND action = 'LIST'",
        ).use { sql ->
            sql.setString(1, subject)
            sql.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private companion object {
        val EVIDENCE_BYTES = byteArrayOf(1, 2, 3)
    }

    private fun count(sql: String, vararg parameters: Any): Long = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { row ->
                check(row.next())
                row.getLong(1)
            }
        }
    }
}
