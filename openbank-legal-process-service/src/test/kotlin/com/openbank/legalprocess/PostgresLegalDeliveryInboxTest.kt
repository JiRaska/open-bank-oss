// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.legalprocess

import com.openbank.legalprocess.isds.IsdsCallException
import com.openbank.legalprocess.isds.IsdsFailureKind
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresLegalDeliveryInboxTest {
    private val db = MigratedPostgres()
    private val dataSource = db.dataSource
    private val inbox = PostgresLegalDeliveryInbox(dataSource)
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))

    @AfterAll
    fun stop() = db.close()

    @Test
    fun `concurrent redelivery records exactly one receipt for CZ SK and DE`() {
        IntakeRoute.entries.forEach { route ->
            val delivery = sample(route)
            val results = race(delivery, delivery)
            val stored = results.filterIsInstance<LegalDeliveryOutcome.Received>().single()
            val duplicate = results.filterIsInstance<LegalDeliveryOutcome.Duplicate>().single()
            assertEquals(stored.receiptId, duplicate.receiptId)
            assertEquals(stored.receiptId, readReceipt(delivery))
        }
    }

    @Test
    fun `concurrent contradictory evidence never overwrites first committed payload`() {
        IntakeRoute.entries.forEach { route ->
            val first = sample(route)
            val second = first.copy(contentSha256 = "b".repeat(64), evidenceId = UUID.randomUUID())
            val results = race(first, second)
            val winner = if (results.first() is LegalDeliveryOutcome.Received) first else second
            val receipt = results.filterIsInstance<LegalDeliveryOutcome.Received>().single()
            assertEquals(1, results.count { it == LegalDeliveryOutcome.Conflict })
            assertEquals(LegalDeliveryOutcome.Duplicate(receipt.receiptId), inbox.record(winner))
            assertEquals(receipt.receiptId, readReceipt(winner))
        }
    }

    @Test
    fun `equal delivery IDs belonging to independent mailboxes remain independent`() {
        val first = sample(IntakeRoute.CZ)
        assertInstanceOf(LegalDeliveryOutcome.Received::class.java, inbox.record(first))
        assertInstanceOf(
            LegalDeliveryOutcome.Received::class.java,
            inbox.record(first.copy(sourceNamespace = "second-mailbox")),
        )
    }

    @Test
    fun `signed ISDS message, delivery info and their checks commit in the same transaction`() {
        val message = pki.sign(TestPki.envelope("42"))
        val delivery = pki.sign(TestPki.deliveryXml("42", 4, "2026-03-02T10:00:00+01:00", null))
        val client = IsdsSoapDownloads.usingTransport { endpoint, request ->
            check(request.contains("<v:dmID>42</v:dmID>"))
            when (endpoint) {
                "dz" -> TestPki.signedSoap("SignedMessageDownload", message)
                "dx" -> TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
                else -> error("Unexpected endpoint")
            }
        }
        val importer = IsdsImport("test-mailbox", client, inbox, verifier)
        val received = assertInstanceOf(LegalDeliveryOutcome.Received::class.java, importer.importMessage("42"))
        assertEquals(LegalDeliveryOutcome.Duplicate(received.receiptId), importer.importMessage("42"))
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT e.signed_message, e.signed_delivery_info FROM legal_delivery_inbox i
                JOIN legal_isds_evidence e USING (evidence_id) WHERE i.receipt_id = ?
                """,
            ).use { statement ->
                statement.setObject(1, received.receiptId)
                statement.executeQuery().use { row ->
                    check(row.next())
                    assertArrayEquals(message, row.getBytes(1))
                    assertArrayEquals(delivery, row.getBytes(2))
                }
            }
        }
        assertEquals(
            listOf("DELIVERY_INFO:VERIFIED", "MESSAGE:VERIFIED"),
            checks(received.receiptId),
        )
        assertEquals(
            "PENDING",
            db.scalar<String>(
                "SELECT delivery_basis FROM legal_isds_delivery_tracking WHERE receipt_id = ?",
                received.receiptId,
            ),
        )
    }

    @Test
    fun `a tampered ISDS message is stored as evidence but recorded UNVERIFIED`() {
        val tampered = pki.sign(TestPki.envelope("44"), trusted = false)
        val delivery = pki.sign(TestPki.deliveryXml("44", 4, "2026-03-02T10:00:00+01:00", null))
        val client = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", tampered)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val received = assertInstanceOf(
            LegalDeliveryOutcome.Received::class.java,
            IsdsImport("test-tampered", client, inbox, verifier).importMessage("44"),
        )
        assertEquals(listOf("DELIVERY_INFO:VERIFIED", "MESSAGE:UNVERIFIED"), checks(received.receiptId))
    }

    @Test
    fun `failed signed delivery download cannot leave an inbox receipt`() {
        val bad = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            when (endpoint) {
                "dz" -> TestPki.signedSoap("SignedMessageDownload", byteArrayOf(1, 2))
                else -> TestPki.soap("GetSignedDeliveryInfo", "<v:dmSignature></v:dmSignature>", "1222")
            }
        }
        val importer = IsdsImport("failed-download", bad, inbox, verifier)
        val failure = assertThrows(IsdsCallException::class.java) { importer.importMessage("43") }
        assertEquals(IsdsFailureKind.PROTOCOL, failure.kind)
        assertEquals(
            0L,
            db.scalar<Long>(
                "SELECT count(*) FROM legal_delivery_inbox WHERE source_namespace = ?",
                "isds:failed-download",
            ),
        )
    }

    private fun checks(receipt: UUID): List<String> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT c.artifact || ':' || c.status FROM legal_delivery_inbox i
            JOIN legal_isds_signature_check c USING (evidence_id) WHERE i.receipt_id = ? ORDER BY 1
            """,
        ).use {
            it.setObject(1, receipt)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun race(first: ObservedLegalDelivery, second: ObservedLegalDelivery): List<LegalDeliveryOutcome> {
        val barrier = CyclicBarrier(2)
        return Executors.newFixedThreadPool(2).use { executor ->
            listOf(first, second).map { delivery ->
                executor.submit<LegalDeliveryOutcome> {
                    barrier.await(10, TimeUnit.SECONDS)
                    inbox.record(delivery)
                }
            }.map { it.get(15, TimeUnit.SECONDS) }
        }
    }

    private fun sample(route: IntakeRoute) = ObservedLegalDelivery(
        "synthetic-mailbox",
        UUID.randomUUID().toString(),
        route,
        UUID.randomUUID(),
        "a".repeat(64),
    )

    private fun readReceipt(delivery: ObservedLegalDelivery): UUID = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT receipt_id, evidence_id, content_sha256, route_country FROM legal_delivery_inbox " +
                "WHERE source_namespace = ? AND delivery_id = ?",
        ).use { statement ->
            statement.setString(1, delivery.sourceNamespace)
            statement.setString(2, delivery.deliveryId)
            statement.executeQuery().use { row ->
                check(row.next())
                assertEquals(delivery.evidenceId, row.getObject("evidence_id", UUID::class.java))
                assertEquals(delivery.contentSha256, row.getString("content_sha256"))
                assertEquals(delivery.route.name, row.getString("route_country"))
                val receipt = row.getObject("receipt_id", UUID::class.java)
                check(!row.next())
                receipt
            }
        }
    }
}
