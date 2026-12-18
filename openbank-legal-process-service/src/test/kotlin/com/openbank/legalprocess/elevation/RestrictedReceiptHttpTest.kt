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
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES ('$restricted', true, ARRAY['FINANCIAL_INTELLIGENCE_UNIT'], 'test', '$TRIAGER')",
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

    /** An elevated admin may triage; that must not buy the triager's own access. */
    @Test
    @TestSecurity(user = TRIAGER, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "tip-sub"),
            Claim(key = "preferred_username", value = TRIAGER),
        ],
    )
    fun `an elevated admin does not see even a receipt they triaged`() {
        elevate("WRITE")
        assertHidden()
    }

    @Test
    @TestSecurity(user = "plain-officer", roles = [LEGAL_OFFICER])
    fun `an ordinary officer does not see a restricted receipt`() = assertHidden()

    @Test
    @TestSecurity(user = "other-intake", roles = [LEGAL_INTAKE])
    fun `intake staff who did not triage it do not see a restricted receipt`() = assertHidden()

    @Test
    @TestSecurity(user = TRIAGER, roles = [LEGAL_INTAKE])
    fun `the intake person who triaged it keeps access`() = assertVisible()

    @Test
    @TestSecurity(user = "counsel", roles = [LEGAL_COUNSEL])
    fun `counsel keeps access`() = assertVisible()

    @Test
    @TestSecurity(user = "supervisor", roles = [LEGAL_SUPERVISOR])
    fun `the legal supervisor keeps access`() = assertVisible()

    @Test
    @TestSecurity(user = "cleared-officer", roles = [LEGAL_OFFICER, LEGAL_RESTRICTED])
    fun `explicit restricted clearance gives access`() = assertVisible()

    private fun assertHidden() {
        val missing = UUID.randomUUID()
        for (path in listOf("", "/originals/message", "/originals/delivery")) {
            assertEquals(404, get("/legal-inbox/$missing$path").statusCode(), "baseline $path")
            assertEquals(404, get("/legal-inbox/$restricted$path").statusCode(), path)
            assertEquals(get("/legal-inbox/$missing$path").body(), get("/legal-inbox/$restricted$path").body(), path)
            assertEquals(200, get("/legal-inbox/$newer$path").statusCode(), "ordinary receipt $path")
        }
        assertEquals(404, post("/legal-inbox/$restricted/extract", "").statusCode())
        assertEquals(200, post("/legal-inbox/$newer/extract", "").statusCode())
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
        const val FIRST_MESSAGE = 918_000
        val next = AtomicInteger()
    }
}
