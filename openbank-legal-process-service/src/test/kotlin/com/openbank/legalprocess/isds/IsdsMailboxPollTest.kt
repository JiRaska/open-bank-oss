// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.MigratedPostgres
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IsdsMailboxPollTest {
    private val db = MigratedPostgres()
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))
    private val store = PostgresIsdsPoll(db.dataSource)
    private val inbox = PostgresLegalDeliveryInbox(db.dataSource)

    @AfterAll
    fun stop() = db.close()

    /** A scripted ISDS: a set of received IDs (listed with offset/limit) and per-ID delivery infos. */
    private inner class FakeIsds(
        val ids: List<String>,
        var deliveryStatus: Int = 4,
        var acceptance: String? = null,
        val failListing: IsdsFailureKind? = null,
    ) {
        val listings = AtomicInteger()
        val deliveryFetches = AtomicInteger()

        val client = IsdsSoapDownloads.usingTransport { endpoint, request ->
            val id = Regex("<v:dmID>([^<]+)").find(request)?.groupValues?.get(1)
            when {
                "GetListOfReceivedMessages" in request -> {
                    listings.incrementAndGet()
                    failListing?.let { throw IsdsCallException(it, "scripted") }
                    val offset = Regex("<v:dmOffset>(\\d+)").find(request)!!.groupValues[1].toInt()
                    val limit = Regex("<v:dmLimit>(\\d+)").find(request)!!.groupValues[1].toInt()
                    TestPki.listing(ids.drop(offset - 1).take(limit))
                }
                endpoint == "dz" -> TestPki.signedSoap("SignedMessageDownload", pki.sign(TestPki.envelope(id!!)))
                else -> {
                    deliveryFetches.incrementAndGet()
                    val xml = TestPki.deliveryXml(id!!, deliveryStatus, "2026-03-02T10:00:00+01:00", acceptance)
                    TestPki.signedSoap("GetSignedDeliveryInfo", pki.sign(xml))
                }
            }
        }
    }

    private fun poll(
        fake: FakeIsds,
        mailbox: String,
        start: Instant,
        registry: SimpleMeterRegistry? = null,
        page: Int = 100,
    ) = IsdsMailboxPoll(store, inbox, fake.client, verifier, mailbox, start, IsdsPollMetrics(registry, mailbox), page)

    @Test
    fun `a window holding more messages than one page still advances and imports everything`() {
        // The old implementation threw "saturated" forever here: 250 messages, 1 s apart.
        val start = Instant.parse("2026-06-02T12:00:00Z")
        val fake = FakeIsds((1..250).map { (1000 + it).toString() })
        val worker = poll(fake, "test-busy", start, page = 10)

        worker.run(start.plusSeconds(300))

        val run = store.recent(listOf("test-busy")).single()
        assertNotNull(run.discoveredAt, "the cursor must advance")
        assertEquals(250, run.discoveredCount)
        assertEquals(26, fake.listings.get(), "exhaustive offset pagination, 25 full pages + 1 short")
        // Import is batched (25 per run): keep running until the backlog drains.
        repeat(12) { i -> worker.run(start.plusSeconds(600L + i * 300)) }
        val stored = db.scalar<Long>(
            "SELECT count(*) FROM legal_delivery_inbox WHERE source_namespace = 'isds:test-busy'",
        )
        assertEquals(250L, stored)
    }

    @Test
    fun `a page budget overrun halves the window instead of sticking`() {
        val start = Instant.parse("2026-06-03T12:00:00Z")
        // 60 messages with page size 1 exceeds MAX_PAGES (50) for the full window.
        val ids = (1..60).map { (5000 + it).toString() }
        var requests = 0
        val client = IsdsSoapDownloads.usingTransport { _, request ->
            requests++
            val from = Instant.parse(Regex("<v:dmFromTime>([^<]+)").find(request)!!.groupValues[1])
            val to = Instant.parse(Regex("<v:dmToTime>([^<]+)").find(request)!!.groupValues[1])
            val offset = Regex("<v:dmOffset>(\\d+)").find(request)!!.groupValues[1].toInt()
            // Spread the 60 messages evenly over the hour; list only those inside [from, to).
            val inWindow = ids.filterIndexed { i, _ ->
                val at = start.plusSeconds(i * 60L)
                !at.isBefore(from) && at.isBefore(to)
            }
            TestPki.listing(inWindow.drop(offset - 1).take(1))
        }
        val worker = IsdsMailboxPoll(store, inbox, client, verifier, "test-halving", start, pageLimit = 1)
        worker.run(start.plus(Duration.ofHours(1)))
        val run = store.recent(listOf("test-halving")).single()
        assertNotNull(run.discoveredAt)
        assertTrue(run.windowThrough.toInstant() < start.plus(Duration.ofHours(1)), "window narrowed")
        assertTrue(run.windowThrough.toInstant() > start, "but it advanced")
    }

    @Test
    fun `authentication failures are counted, logged and leave the cursor in place`() {
        val start = Instant.parse("2026-06-04T12:00:00Z")
        val registry = SimpleMeterRegistry()
        val fake = FakeIsds(emptyList(), failListing = IsdsFailureKind.AUTH)
        poll(fake, "test-auth", start, registry).run(start.plusSeconds(300))

        val run = store.recent(listOf("test-auth")).single()
        assertEquals("DISCOVERY_FAILED", run.status)
        assertEquals("AUTH", run.failureKind)
        assertNull(run.discoveredAt)
        assertEquals(1.0, registry.get(IsdsPollMetrics.FAILURES).tag("kind", "auth").counter().count())
        assertEquals(
            1.0,
            registry.get(IsdsPollMetrics.RUNS).tag("kind", "POLL").tag("outcome", "DISCOVERY_FAILED").counter().count(),
        )
        assertTrue(registry.find(IsdsPollMetrics.LAST_COMPLETE).gauges().isEmpty(), "never seeded from EPOCH")
    }

    @Test
    fun `last complete run gauge is seeded from the database at startup`() {
        val start = Instant.parse("2026-06-05T12:00:00Z")
        poll(FakeIsds(emptyList()), "test-seed", start).run(start.plusSeconds(300))
        val registry = SimpleMeterRegistry()
        poll(FakeIsds(emptyList()), "test-seed", start, registry).seedMetrics()
        val seeded = registry.get(IsdsPollMetrics.LAST_COMPLETE).gauge().value()
        assertTrue(seeded > Instant.now().minusSeconds(120).epochSecond, "seeded from the recorded run, not EPOCH")
        assertEquals(0.0, registry.get(IsdsPollMetrics.PENDING_AGE).gauge().value())
    }

    @Test
    fun `delivery info is re-fetched until final and every version is kept`() {
        val start = Instant.parse("2026-06-06T12:00:00Z")
        val fake = FakeIsds(listOf("7001"), deliveryStatus = 4)
        val worker = poll(fake, "test-delivery", start)
        worker.run(start.plusSeconds(300))
        val receipt = db.scalar<UUID>(
            "SELECT receipt_id FROM legal_delivery_inbox WHERE source_namespace = 'isds:test-delivery'",
        )!!
        assertEquals("PENDING", basis(receipt))
        assertEquals(
            LocalDate.parse("2026-03-12"),
            db.scalar<java.sql.Date>(
                "SELECT fiction_date FROM legal_isds_delivery_tracking WHERE receipt_id = ?",
                receipt,
            )!!.toLocalDate(),
        )

        fake.deliveryStatus = 6
        fake.acceptance = "2026-03-03T09:00:00+01:00"
        makeDue(receipt)
        worker.run(start.plusSeconds(600))

        assertEquals("ACCEPTED", basis(receipt))
        assertEquals(
            "FINAL",
            db.scalar<String>("SELECT tracking_state FROM legal_isds_delivery_tracking WHERE receipt_id = ?", receipt),
        )
        assertEquals(
            2L,
            db.scalar<Long>("SELECT count(*) FROM legal_isds_delivery_info_version WHERE receipt_id = ?", receipt),
        )
        val fetches = fake.deliveryFetches.get()
        makeDue(receipt)
        worker.run(start.plusSeconds(900))
        assertEquals(fetches, fake.deliveryFetches.get(), "a final delivery is not fetched again")

        assertThrows<SQLException> {
            db.dataSource.connection.use { c ->
                c.createStatement().use { it.execute("DELETE FROM legal_isds_delivery_info_version") }
            }
        }
    }

    @Test
    fun `a skipped run never reports discovery success`() {
        val start = Instant.parse("2026-06-09T12:00:00Z")
        val worker = poll(FakeIsds(emptyList()), "test-liveness", start)
        worker.run(start.plusSeconds(300))
        assertTrue(worker.lastDiscoveryOk)
        val holder = store.tryLease("test-liveness", Duration.ofMinutes(5))!!
        worker.run(start.plusSeconds(600))
        assertTrue(!worker.lastDiscoveryOk, "a lease-skipped run must not carry the previous success")
        store.releaseLease("test-liveness", holder)
    }

    @Test
    fun `reconciliation over a saturated day halves the slice and completes`() {
        val now = Instant.parse("2026-06-10T12:00:00Z")
        val from = now.minus(Duration.ofDays(1))
        // 300 messages spread over the single day; page size 5 => 60 pages > MAX_PAGES for the whole day.
        val ids = (1..300).map { (9000 + it).toString() }
        val client = IsdsSoapDownloads.usingTransport { _, request ->
            val f = Instant.parse(Regex("<v:dmFromTime>([^<]+)").find(request)!!.groupValues[1])
            val t = Instant.parse(Regex("<v:dmToTime>([^<]+)").find(request)!!.groupValues[1])
            val offset = Regex("<v:dmOffset>(\\d+)").find(request)!!.groupValues[1].toInt()
            val inside = ids.filterIndexed { i, _ ->
                val at = from.plusSeconds(i * 280L)
                !at.isBefore(f) && at.isBefore(t)
            }
            TestPki.listing(inside.drop(offset - 1).take(5))
        }
        IsdsMailboxPoll(store, inbox, client, verifier, "test-busy-day", from, pageLimit = 5).reconcile(now)
        val run = store.recent(listOf("test-busy-day")).single()
        assertNotNull(run.discoveredAt, run.toString())
        assertEquals(300, run.discoveredCount)
    }

    @Test
    fun `reconciliation re-lists 90 days and enqueues what the cursor missed`() {
        val now = Instant.parse("2026-06-07T12:00:00Z")
        val fake = FakeIsds(listOf("8001", "8002"))
        val worker = poll(fake, "test-reconcile", now.minus(Duration.ofDays(200)))
        worker.reconcile(now)
        val run = store.recent(listOf("test-reconcile")).single()
        assertEquals("RECONCILE", run.runKind)
        assertEquals(90, fake.listings.get(), "one listing per day over the ISDS retention window")
        assertEquals(2L, db.scalar<Long>("SELECT count(*) FROM legal_isds_pending WHERE mailbox = 'test-reconcile'"))
    }

    @Test
    fun `a second worker cannot run while the lease is held, and no connection is pinned`() {
        val start = Instant.parse("2026-06-08T12:00:00Z")
        val holder = store.tryLease("test-locked", Duration.ofMinutes(5))!!
        val fake = FakeIsds(emptyList())
        assertNull(poll(fake, "test-locked", start).run(start.plusSeconds(300)))
        assertEquals(0, fake.listings.get())
        store.releaseLease("test-locked", holder)

        // During an ISDS call, the run must not hold a pooled connection.
        val counting = CountingDataSource(db.dataSource)
        val countingStore = PostgresIsdsPoll(counting)
        var openDuringCall = -1
        val client = IsdsSoapDownloads.usingTransport { _, _ ->
            openDuringCall = counting.open.get()
            TestPki.listing(emptyList())
        }
        IsdsMailboxPoll(countingStore, PostgresLegalDeliveryInbox(counting), client, verifier, "test-locked", start)
            .run(start.plusSeconds(300))
        assertEquals(0, openDuringCall)
    }

    private fun basis(receipt: UUID) =
        db.scalar<String>("SELECT delivery_basis FROM legal_isds_delivery_tracking WHERE receipt_id = ?", receipt)

    private fun makeDue(receipt: UUID) {
        db.dataSource.connection.use { c ->
            c.prepareStatement(
                "UPDATE legal_isds_delivery_tracking SET next_check_at = clock_timestamp() WHERE receipt_id = ?",
            )
                .use {
                    it.setObject(1, receipt)
                    it.executeUpdate()
                }
        }
    }
}

/** Counts connections currently borrowed and not yet closed. */
private class CountingDataSource(private val delegate: DataSource) : DataSource by delegate {
    val open = AtomicInteger()

    override fun getConnection(): java.sql.Connection {
        val connection = delegate.connection
        open.incrementAndGet()
        return java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(java.sql.Connection::class.java),
        ) { _, method, args ->
            if (method.name == "close") open.decrementAndGet()
            try {
                method.invoke(connection, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        } as java.sql.Connection
    }
}
