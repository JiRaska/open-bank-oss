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
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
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
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

private const val TRIAGER = "triage-person"
private const val TRIAGER_SUB = "triage-sub"

/** Tipping-off: a receipt triaged restricted does not exist for anyone without clearance (ADR-0406 D7). */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class RestrictedReceiptHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val pki = TestPki.shared

    private lateinit var restricted: UUID
    private lateinit var older: UUID
    private lateinit var newer: UUID

    @BeforeEach
    fun receipts() {
        older = import()
        restricted = import()
        newer = import()
        execute(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by, " +
                "triager_sub) VALUES ('$restricted', true, ARRAY['FINANCIAL_INTELLIGENCE_UNIT'], 'test', '$TRIAGER', " +
                "'$TRIAGER_SUB')",
        )
    }

    @AfterEach
    fun endElevations() =
        execute("UPDATE legal_admin_elevation SET status = 'ENDED', ended_at = now() WHERE status <> 'ENDED'")

    @Test
    @TestSecurity(user = "tip-admin", roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "tip-sub"),
            Claim(key = "preferred_username", value = "tip-admin"),
        ],
    )
    fun `a READ elevation into every legal role does not reveal a restricted receipt`() {
        elevate("READ")
        assertHidden()
    }

    @Test
    @TestSecurity(user = "tip-admin", roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "tip-sub"),
            Claim(key = "preferred_username", value = "tip-admin"),
        ],
    )
    fun `a WRITE elevation into every legal role does not reveal a restricted receipt`() {
        elevate("WRITE")
        assertHidden()
    }

    /** Same person, same sub, and the elevation adds the intake role: still not a directly held one. */
    @Test
    @TestSecurity(user = TRIAGER, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = TRIAGER_SUB),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `the triager does not see it through an elevation`() {
        elevate("WRITE")
        assertHidden()
    }

    @Test
    @TestSecurity(user = "tip-admin", roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "tip-sub"),
            Claim(key = "preferred_username", value = "tip-admin"),
        ],
    )
    fun `triage under an elevation records no triager`() {
        elevate("WRITE")
        assertEquals(201, post("/legal-inbox/$newer/classification", TRIAGE).statusCode())
        assertEquals(1L, count("$TRIAGES_OF '$newer' AND triager_sub IS NULL"))
        assertEquals(404, get("/legal-inbox/$newer").statusCode())
    }

    @Test
    @TestSecurity(user = "plain-officer", roles = [LEGAL_OFFICER])
    fun `an ordinary officer does not see a restricted receipt`() = assertHidden(intake = false)

    @Test
    @TestSecurity(user = "other-intake", roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "other-intake-sub"),
            Claim(key = "preferred_username", value = "other-intake"),
        ],
    )
    fun `intake staff who did not triage it do not see a restricted receipt`() = assertHidden()

    @Test
    @TestSecurity(user = TRIAGER, roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = TRIAGER_SUB),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `the intake person who triaged it keeps access`() {
        assertVisible()
        // The same through the API, so the recorded sub is the one the read compares.
        assertEquals(201, post("/legal-inbox/$newer/classification", TRIAGE).statusCode())
        assertEquals(1L, count("$TRIAGES_OF '$newer' AND triager_sub = '$TRIAGER_SUB'"))
        assertEquals(200, get("/legal-inbox/$newer").statusCode())
    }

    @Test
    @TestSecurity(user = TRIAGER, roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "another-person"),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `another person given the triager's username does not inherit access`() = assertHidden()

    @Test
    @TestSecurity(user = TRIAGER, roles = [LEGAL_OFFICER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = TRIAGER_SUB),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `the triager loses access once they no longer hold the intake role`() = assertHidden(intake = false)

    @Test
    @TestSecurity(user = TRIAGER, roles = [LEGAL_INTAKE])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = TRIAGER_SUB),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `a triage recorded without a sub gives nobody the triager exception`() {
        val legacy = import()
        execute(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES ('$legacy', true, ARRAY['FINANCIAL_INTELLIGENCE_UNIT'], 'test', '$TRIAGER')",
        )
        assertEquals(404, get("/legal-inbox/$legacy").statusCode())
    }

    @Test
    @TestSecurity(user = "counsel", roles = [LEGAL_COUNSEL])
    fun `counsel keeps access`() = assertVisible()

    @Test
    @TestSecurity(user = "supervisor", roles = [LEGAL_SUPERVISOR])
    fun `the legal supervisor keeps access`() = assertVisible()

    @Test
    @TestSecurity(user = "cleared-officer", roles = [LEGAL_OFFICER, LEGAL_RESTRICTED])
    fun `explicit restricted clearance gives access`() = assertVisible()

    /** Assignment and attestation need intake, so an officer gets the same 403 for every receipt. */
    private fun assertHidden(intake: Boolean = true) {
        val missing = UUID.randomUUID()
        for (path in listOf("", "/originals/message", "/originals/delivery")) {
            assertEquals(404, get("/legal-inbox/$missing$path").statusCode(), "baseline $path")
            assertEquals(404, get("/legal-inbox/$restricted$path").statusCode(), path)
            assertEquals(get("/legal-inbox/$missing$path").body(), get("/legal-inbox/$restricted$path").body(), path)
            assertEquals(200, get("/legal-inbox/$newer$path").statusCode(), "ordinary receipt $path")
        }
        assertEquals(404, post("/legal-inbox/$restricted/extract", "").statusCode())
        assertEquals(200, post("/legal-inbox/$newer/extract", "").statusCode())
        val assign = { id: UUID, revision: Int ->
            val body = """{"team":"LEGAL_REVIEW_CZ","expectedRevision":$revision}"""
            post("/legal-inbox/$id/assignment", body).statusCode()
        }
        val attest = { id: UUID, revision: Int ->
            val body = """{"debtorPartyId":"${UUID.randomUUID()}","expectedRevision":$revision}"""
            post("/legal-inbox/$id/court-notice-attestation", body).statusCode()
        }
        // A stale revision on a visible receipt is a 409: the route is reachable, the 404 is the filter.
        assertAll(
            { assertEquals(if (intake) 404 else 403, assign(restricted, 0), "assignment") },
            { assertEquals(if (intake) 409 else 403, assign(newer, STALE), "assignment of an ordinary receipt") },
            { assertEquals(if (intake) 404 else 403, attest(restricted, 0), "attestation") },
            { assertEquals(if (intake) 409 else 403, attest(newer, STALE), "attestation of an ordinary receipt") },
        )
        assertEquals(0L, count("SELECT count(*) FROM legal_inbox_review WHERE receipt_id = '$restricted'"))
        assertEquals(0L, count("SELECT count(*) FROM legal_inbox_audit WHERE receipt_id = '$restricted'"))

        // The page closes over the hidden row: no hole, and offsets count visible rows only.
        val page = page(0)
        assertEquals(listOf(newer, older), page.take(2))
        assertEquals(older, page(1).first())
    }

    private fun assertVisible() {
        for (path in listOf("", "/originals/message", "/originals/delivery")) {
            assertEquals(200, get("/legal-inbox/$restricted$path").statusCode(), path)
        }
        assertEquals(200, post("/legal-inbox/$restricted/extract", "").statusCode())
        assertEquals(listOf(newer, restricted, older), page(0).take(3))
    }

    private fun elevate(access: String) {
        val roles = ELEVATABLE_ROLES.joinToString(",") { "\"$it\"" }
        val body = """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#18800",""" +
            """"roles":[$roles],"access":"$access"}"""
        val response = post("/admin-elevations", body)
        assertEquals(201, response.statusCode(), response.body())
    }

    private fun page(offset: Int): List<UUID> {
        val response = get("/legal-inbox?offset=$offset")
        assertEquals(200, response.statusCode())
        val items = json.readTree(response.body())["items"].map { UUID.fromString(it["receiptId"].asText()) }
        assertTrue(items.isNotEmpty())
        return items
    }

    private fun import(): UUID {
        val id = (FIRST_MESSAGE + next.getAndIncrement()).toString()
        val message = pki.sign(TestPki.envelope(id))
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-03-02T10:00:00+01:00", null))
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
        return (outcome as LegalDeliveryOutcome.Received).receiptId
    }

    private fun get(path: String): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(URI.create("$api$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun post(path: String, body: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create("$api$path")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun execute(sql: String) {
        dataSource.connection.use { db -> db.createStatement().use { it.execute(sql) } }
    }

    private fun count(sql: String): Long = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(sql).use {
                it.next()
                it.getLong(1)
            }
        }
    }

    private companion object {
        const val STALE = 99
        const val FIRST_MESSAGE = 918_000
        const val TRIAGE = """{"restricted":true,"allowedBases":["FINANCIAL_INTELLIGENCE_UNIT"],"reason":"test"}"""
        const val TRIAGES_OF = "SELECT count(*) FROM legal_receipt_classification WHERE receipt_id ="
        val next = AtomicInteger()
    }
}
