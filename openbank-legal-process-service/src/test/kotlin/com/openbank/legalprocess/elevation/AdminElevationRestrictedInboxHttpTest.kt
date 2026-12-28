// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.case.CreateLegalCase
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalCaseStore
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.legalprocess.case.LegalInstrumentSnapshot
import com.openbank.legalprocess.case.caseReceiptEvidenceReference
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.review.LEGAL_INTAKE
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

private const val INBOX_ADMIN = "inbox-elevation-admin"
private const val INBOX_ADMIN_SUB = "inbox-admin-sub"

/**
 * ADR-0406 D7: an approved, unexpired restricted elevation is the only way an admin sees a receipt
 * classified as restricted. Each test also reads an unrestricted receipt where the elevation allows
 * it, so "not visible" cannot pass because the whole inbox is closed.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationRestrictedInboxHttpTest {
    @Inject
    internal lateinit var store: PostgresAdminElevationStore

    @Inject
    internal lateinit var cases: LegalCaseStore

    @Inject
    internal lateinit var settings: AdminElevationSettings

    @Inject
    lateinit var dataSource: DataSource

    @TestHTTPResource("/api/v1/legal-inbox")
    lateinit var url: URI

    private val client = HttpClient.newHttpClient()
    private val pki = TestPki.shared

    @AfterEach
    fun reset() {
        store.clock = Clock.systemUTC()
        store.end(INBOX_ADMIN_SUB)
    }

    @Test
    @TestSecurity(user = INBOX_ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = INBOX_ADMIN_SUB),
            Claim(key = "preferred_username", value = INBOX_ADMIN),
        ],
    )
    fun `an approved restricted elevation sees the restricted receipt, and each read is audited`() {
        val (restricted, open) = receipts("919951", "919952")
        val case = linkReceipt(restricted)
        val other = import("919961")
        classify(other, true, "CRIMINAL_PROCEEDINGS")
        linkReceipt(other)
        val elevation = elevate(ElevationAccess.WRITE, restricted = true, caseId = case)

        assertTrue(listed(restricted))
        assertFalse(listed(open))
        assertFalse(listed(other))
        assertEquals(List(3) { 404 }, statuses(other).take(3))
        assertEquals(listOf(200, 200, 200, 403, 403, 403), statuses(restricted))
        assertEquals(200, send("?offset=0&note=private").statusCode())
        assertEquals(1L, auditedPath(elevation, "%/legal-inbox?offset=0"), "the page offset, and no other query value")
        assertEquals(6L, auditedRequests(elevation, restricted), "one row for every request on the receipt")
    }

    @Test
    @TestSecurity(user = INBOX_ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = INBOX_ADMIN_SUB),
            Claim(key = "preferred_username", value = INBOX_ADMIN),
        ],
    )
    fun `an unapproved restricted elevation sees nothing`() {
        val (restricted, _) = receipts("919953", "919954")
        store.request(
            INBOX_ADMIN_SUB,
            request(ElevationAccess.WRITE, true, linkReceipt(restricted)),
            true,
            settings.ttlFor(true),
        )

        assertEquals(403, send("").statusCode())
        assertEquals(List(OPERATIONS) { 403 }, statuses(restricted))
    }

    @Test
    @TestSecurity(user = INBOX_ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = INBOX_ADMIN_SUB),
            Claim(key = "preferred_username", value = INBOX_ADMIN),
        ],
    )
    fun `an expired restricted elevation sees nothing`() {
        val (restricted, _) = receipts("919955", "919956")
        elevate(ElevationAccess.WRITE, restricted = true, caseId = linkReceipt(restricted))
        assertEquals(200, send("/$restricted").statusCode(), "control: visible before expiry")
        store.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(31))

        assertEquals(403, send("").statusCode())
        assertEquals(List(OPERATIONS) { 403 }, statuses(restricted))
    }

    @Test
    @TestSecurity(user = INBOX_ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = INBOX_ADMIN_SUB),
            Claim(key = "preferred_username", value = INBOX_ADMIN),
        ],
    )
    fun `an ordinary READ elevation does not see the restricted receipt`() {
        ordinaryElevationIsBlind(ElevationAccess.READ, "919957", "919958")
    }

    @Test
    @TestSecurity(user = INBOX_ADMIN, roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = INBOX_ADMIN_SUB),
            Claim(key = "preferred_username", value = INBOX_ADMIN),
        ],
    )
    fun `an ordinary WRITE elevation does not see the restricted receipt`() {
        ordinaryElevationIsBlind(ElevationAccess.WRITE, "919959", "919960")
    }

    private fun ordinaryElevationIsBlind(access: ElevationAccess, restrictedMessage: String, openMessage: String) {
        val (restricted, open) = receipts(restrictedMessage, openMessage)
        elevate(access, restricted = false)

        assertTrue(listed(open), "control: the inbox itself is open")
        assertEquals(listOf(200, 200, 200, 200, 409, 200), statuses(open), "control: an ordinary receipt")
        assertFalse(listed(restricted))
        assertEquals(List(OPERATIONS) { 404 }, statuses(restricted))
    }

    private fun request(access: ElevationAccess, restricted: Boolean, caseId: UUID?) = ElevationRequest.validate(
        "Repair a stuck legal receipt for issue triage",
        "#18800",
        listOf(LEGAL_INTAKE, LEGAL_SUPERVISOR),
        access.name,
        restricted,
        caseId,
    )

    private fun elevate(access: ElevationAccess, restricted: Boolean, caseId: UUID? = null): UUID {
        val approval = settings.approvalRequired(restricted)
        val created = store.request(
            INBOX_ADMIN_SUB,
            request(access, restricted, caseId),
            approval,
            settings.ttlFor(restricted),
        )
        if (approval) store.approve(created.id, "second-admin-sub", settings, restricted, caseId)
        return created.id
    }

    /**
     * Detail, both originals, extract, attestation, assignment: every per-receipt operation of the
     * inbox. The attestation sends a stale revision, so a visible receipt answers 409.
     */
    private fun statuses(id: UUID): List<Int> = listOf(
        send("/$id"),
        send("/$id/originals/message"),
        send("/$id/originals/delivery"),
        send("/$id/extract", ""),
        send("/$id/court-notice-attestation", """{"debtorPartyId":"${UUID.randomUUID()}","expectedRevision":99}"""),
        send("/$id/assignment", """{"team":"LEGAL_REVIEW_CZ","expectedRevision":0}"""),
    ).map { it.statusCode() }

    private fun listed(id: UUID): Boolean {
        val response = send("")
        assertEquals(200, response.statusCode())
        return response.body().contains(id.toString())
    }

    private fun send(path: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("$url$path"))
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** One receipt classified as restricted, and one classified as unrestricted. */
    private fun receipts(restrictedMessage: String, openMessage: String): Pair<UUID, UUID> {
        val restricted = import(restrictedMessage)
        val open = import(openMessage)
        classify(restricted, true, "CRIMINAL_PROCEEDINGS")
        classify(open, false, "COURT_EXECUTOR")
        return restricted to open
    }

    private fun import(id: String): UUID {
        val source = pki.sign(TestPki.envelope(id))
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-03-02T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val inbox = PostgresLegalDeliveryInbox(dataSource)
        val verifier = IsdsSignatureVerifier(listOf(pki.ca))
        val outcome = IsdsImport("synthetic-inbox", downloads, inbox, verifier).importMessage(id)
        return (outcome as LegalDeliveryOutcome.Received).receiptId
    }

    private fun linkReceipt(id: UUID): UUID {
        val time = Instant.parse("2026-12-03T10:00:00Z")
        val evidence = LegalInstrumentSnapshot(
            LegalInstrumentKind.ENFORCEMENT, "CZ", UUID.randomUUID(), time, time, null, time, time,
            "EX-1", caseReceiptEvidenceReference(id), "", "cz-2026.1", mapOf("scope" to "test"),
        )
        return cases.create(
            LegalCaseActor("test-officer", true, listOf("isds:synthetic-inbox")),
            CreateLegalCase("CASE-$id", true, evidence),
        ).caseId
    }

    private fun classify(id: UUID, restricted: Boolean, basis: String) = dataSource.connection.use { db ->
        db.prepareStatement(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES (?, ?, ARRAY[?], 'synthetic classification', 'test-intake')",
        ).use {
            it.setObject(1, id)
            it.setBoolean(2, restricted)
            it.setString(3, basis)
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun auditedRequests(elevation: UUID, receipt: UUID): Long = auditedPath(elevation, "%$receipt%")

    private fun auditedPath(elevation: UUID, pattern: String): Long = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT count(*) FROM legal_admin_elevation_log " +
                "WHERE elevation_id = ? AND event = 'REQUEST' AND restricted AND path LIKE ?",
        ).use {
            it.setObject(1, elevation)
            it.setString(2, pattern)
            it.executeQuery().use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }
    }

    private companion object {
        const val OPERATIONS = 6
    }
}
