// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.MigratedPostgres
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsAuthMode
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.reply.DisclosureField
import com.openbank.legalprocess.reply.DueDateSource
import com.openbank.legalprocess.reply.LegalBasis
import com.openbank.legalprocess.reply.PostgresReplyOutbox
import com.openbank.legalprocess.reply.PostgresReplyStore
import com.openbank.legalprocess.reply.ReceiptCaseFixture
import com.openbank.legalprocess.reply.RecipientSource
import com.openbank.legalprocess.reply.ReplyActor
import com.openbank.legalprocess.reply.ReplyAttachment
import com.openbank.legalprocess.reply.ReplyDraftInput
import com.openbank.legalprocess.reply.ReplyMetrics
import com.openbank.legalprocess.reply.ReplyMissing
import com.openbank.legalprocess.reply.ReplyRefusal
import com.openbank.legalprocess.reply.ReplyRefused
import com.openbank.legalprocess.reply.ReplyRules
import com.openbank.legalprocess.reply.ReplyRulesTest
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.ReplySla
import com.openbank.legalprocess.reply.ReplyStatus
import com.openbank.legalprocess.reply.ReplyView
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.worm.EvidenceBackend
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.synthetic.SyntheticTaint
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.enterprise.inject.Instance
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The §304c(1) court-notification flow against real migrations: event -> obligations per court ->
 * four-eyes notice over the reply machinery -> escalation. Every positive case has its negative.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourtNotificationWorkflowTest {
    private val db = MigratedPostgres()
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))
    private val settings = ReplySettings(
        db.dataSource,
        false,
        IsdsSoapDownloads.Environment.PUBLIC_TEST,
        false,
        IsdsAuthMode.BASIC,
        Optional.empty(),
        Optional.empty(),
        15,
        10,
        EvidenceBackend.POSTGRES,
        Optional.empty(),
        Optional.empty(),
        "legal-process/",
    )
    private val replies = PostgresReplyStore(db.dataSource, verifier, settings)

    /** "Today" for the store is 2026-12-20 in Prague. */
    private val clock = Clock.fixed(Instant.parse("2026-12-20T09:00:00Z"), ZoneOffset.UTC)
    private val store =
        PostgresCourtNotifications(db.dataSource, verifier, replies, clock, CourtNotificationPolicy(30, 1095))
    private val registry = SimpleMeterRegistry()
    private val metrics = CourtNotificationMetrics(instance(registry))
    private val consumer = CourtNotificationConsumer(store, metrics, ObjectMapper(), 7)
    private val nextId = AtomicInteger(9100)

    private val officer = actor("officer-subject")
    private val approver = actor("approver-subject")

    @AfterAll
    fun close() = db.close()

    @Test
    fun `an established account raises one obligation per verified attested court, idempotently`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "aaa1111")
        val courtA = courtNotice(party, senderBox = "aaa1111") // same court again: ONE obligation, newest notice
        val courtB = courtNotice(party, senderBox = "bbb2222")
        courtNotice(party, senderBox = "ccc3333", trusted = false) // unverified: never a recipient
        courtNotice(UUID.randomUUID(), senderBox = "ddd4444") // another debtor's court
        courtNotice(party, senderBox = "eee5555", attest = false) // never attested for this debtor

        val request = UUID.randomUUID()
        val eventId = UUID.randomUUID()
        consumer.consume(established(eventId, request, party, LocalDate.parse("2026-12-10")))

        val obligations = obligationsFor(eventId)
        assertEquals(2, obligations.size)
        assertEquals(setOf(courtA, courtB), obligations.map { it.second }.toSet())
        obligations.forEach { assertEquals(LocalDate.parse("2026-12-17"), it.third) }
        assertEquals(1.0, counter("recorded"))

        // Redelivery (same event id) and republish (new id, same request and kind) create nothing.
        consumer.consume(established(eventId, request, party, LocalDate.parse("2026-12-10")))
        consumer.consume(established(UUID.randomUUID(), request, party, LocalDate.parse("2026-12-10")))
        assertEquals(2, obligationsFor(eventId).size)
        assertEquals(
            2L,
            count(
                "SELECT count(*) FROM legal_court_notification n JOIN legal_court_notification_trigger t USING (event_id) WHERE t.request_id = ?",
                request,
            ),
        )
        assertEquals(2.0, counter("duplicate"))
    }

    @Test
    fun `a duplicate account uses courtsNotifyBy, and unmatched, synthetic and malformed events are distinguished`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "fff6666")
        val dup = UUID.randomUUID()
        consumer.consume(duplicate(dup, UUID.randomUUID(), party, LocalDate.parse("2026-12-24")))
        assertEquals(listOf(LocalDate.parse("2026-12-24")), obligationsFor(dup).map { it.third })

        // No attested court notice for the debtor: one durable UNMATCHED duty, counted.
        val lonely = UUID.randomUUID()
        consumer.consume(established(lonely, UUID.randomUUID(), UUID.randomUUID(), LocalDate.parse("2026-12-10")))
        assertEquals(listOf<UUID?>(null), obligationsFor(lonely).map { it.second })
        assertEquals(1.0, counter("unmatched"))

        // A second, DIFFERENT duplicate on the same request is a new duty; the same one is not.
        val request = UUID.randomUUID()
        val other = UUID.randomUUID()
        val first = UUID.randomUUID()
        consumer.consume(duplicate(first, request, party, LocalDate.parse("2026-12-24"), other))
        consumer.consume(duplicate(UUID.randomUUID(), request, party, LocalDate.parse("2026-12-24"), other))
        val second = UUID.randomUUID()
        consumer.consume(duplicate(second, request, party, LocalDate.parse("2026-12-26")))
        assertEquals(1, obligationsFor(first).size)
        assertEquals(1, obligationsFor(second).size)

        // ADR-0252: a synthetic event never notifies a real court.
        val synthetic = UUID.randomUUID()
        consumer.consume(
            established(synthetic, UUID.randomUUID(), party, LocalDate.parse("2026-12-10"), tainted = true),
        )
        assertEquals(0, obligationsFor(synthetic).size)
        assertEquals(1.0, counter("synthetic"))

        // Ours but unreadable: thrown (so the connector dead-letters it), nothing recorded.
        val broken = record(ESTABLISHED, UUID.randomUUID(), """{"aggregateId":"not-a-uuid"}""")
        assertThrows<MalformedCourtNotificationEvent> { consumer.consume(broken) }
        val noEventId = record(ESTABLISHED, null, payload(UUID.randomUUID(), party, "\"establishedOn\":\"2026-12-10\""))
        assertThrows<MalformedCourtNotificationEvent> { consumer.consume(noEventId) }
        assertEquals(2.0, counter("malformed"))

        // Every other event type on the topic is ignored without a trace.
        val before = count("SELECT count(*) FROM legal_court_notification_trigger")
        consumer.consume(record("AccountCreated", UUID.randomUUID(), "{}"))
        assertEquals(before, count("SELECT count(*) FROM legal_court_notification_trigger"))
    }

    @Test
    fun `the notice is four-eyes, pinned to the court, statutory-dated and one live draft at a time`() {
        val party = UUID.randomUUID()
        val notice = courtNotice(party, senderBox = "ggg7777")
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first

        refused(ReplyRefusal.BASIS_NOT_ALLOWED) { store.draft(id, officer, input(LegalBasis.TAX_ADMINISTRATION)) }
        // The store path validates too, not only HTTP: a non-PDF/A, an oversized set, a scope
        // breach and a requested due date are all refused before anything is written.
        refused(ReplyRefusal.ATTACHMENT_INVALID) {
            store.draft(
                id,
                officer,
                input(
                    attachments = listOf(ReplyAttachment("x.pdf", "application/pdf", "%PDF-1.7 plain".toByteArray())),
                ),
            )
        }
        refused(ReplyRefusal.ATTACHMENTS_TOO_LARGE) {
            val big = ReplyRulesTest.pdfA("velky.pdf").content + ByteArray(ReplyRules.MAX_TOTAL_BYTES)
            store.draft(id, officer, input(attachments = listOf(ReplyAttachment("velky.pdf", "application/pdf", big))))
        }
        refused(ReplyRefusal.SCOPE_EXCEEDED) {
            store.draft(id, officer, input(fields = setOf(DisclosureField.SAFE_DEPOSIT_BOX)))
        }
        refused(ReplyRefusal.FIELD_INVALID) { store.draft(id, officer, input(dueDate = LocalDate.parse("2027-01-31"))) }
        assertEquals(0L, count("SELECT count(*) FROM legal_court_notification_reply WHERE notification_id = ?", id))
        val draft = store.draft(id, officer, input())
        assertEquals(notice, draft.receiptId)
        assertEquals("ggg7777", draft.recipientBox)
        assertEquals(RecipientSource.INBOUND_SENDER, draft.recipientSource)
        assertEquals(DueDateSource.STATUTORY, draft.dueSource)
        assertEquals(LocalDate.parse("2026-12-17"), draft.dueDate)
        assertEquals(CourtNotificationStatus.DRAFTED, store.detail(id, officer).status)

        // Exactly one live notice per obligation.
        refused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED) { store.draft(id, actor("other-officer"), input()) }

        // Maker never approves; a different approver does and the outbox row appears.
        refused(ReplyRefusal.MAKER_IS_CHECKER) { replies.approve(draft.replyId, officer, 0, draft.contentSha256) }
        refused(ReplyRefusal.MACHINE_PRINCIPAL) {
            replies.approve(draft.replyId, actor("service-account-openbank-services"), 0, draft.contentSha256)
        }
        val approved = replies.approve(draft.replyId, approver, 0, draft.contentSha256)
        assertEquals(ReplyStatus.APPROVED, approved.status)
        assertEquals(1L, count("SELECT count(*) FROM legal_reply_outbox WHERE reply_id = ?", draft.replyId))
        refused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED) { store.draft(id, actor("other-officer"), input()) }
        assertEquals(1, audit(id).count { it == "DRAFT" }, "only the successful draft is audited")
    }

    @Test
    fun `a withdrawn draft reopens the obligation and only delivery discharges it`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "hhh8888")
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first

        val first = store.draft(id, officer, input())
        replies.withdraw(first.replyId, officer, 0)
        assertEquals(CourtNotificationStatus.OPEN, store.detail(id, officer).status)
        val second = store.draft(id, officer, input())
        replies.approve(second.replyId, approver, 0, second.contentSha256)
        markSent(second.replyId, deliveryBasis = "PENDING")
        assertEquals(CourtNotificationStatus.SENT, store.detail(id, officer).status)
        assertTrue(store.open(officer, 0).any { it.notificationId == id })
        markDelivered(second.replyId)
        val done = store.detail(id, officer)
        assertEquals(CourtNotificationStatus.DELIVERED, done.status)
        assertFalse(done.overdue)
        assertFalse(store.open(officer, 0).any { it.notificationId == id })
    }

    @Test
    fun `overdue obligations escalate exactly once and a discharged one never does`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "iii9999")
        courtNotice(party, senderBox = "jjj0000")
        val event = UUID.randomUUID()
        // establishedOn 2026-12-01 -> due 2026-12-08, before the fixed "today" of 2026-12-20.
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-01")))
        val (open, discharged) = obligationsFor(event).map { it.first }
        val notice = store.draft(discharged, officer, input())
        replies.approve(notice.replyId, approver, 0, notice.contentSha256)
        markSent(notice.replyId, deliveryBasis = "ACCEPTED")

        val escalated = store.escalateOverdue()
        assertTrue(escalated >= 1)
        assertTrue(store.detail(open, officer).escalatedAt != null)
        assertNull(store.detail(discharged, officer).escalatedAt)
        assertEquals(0, store.escalateOverdue(), "escalation is once per obligation")
        assertEquals(listOf("ESCALATE"), audit(open).filter { it == "ESCALATE" })

        val sla = store.measure()
        assertTrue(sla.overdue >= 1 && sla.oldestOverdueSeconds > 0)
        metrics.measured(sla)
        assertEquals(sla.overdue.toDouble(), metrics.value(CourtNotificationMetrics.OVERDUE))
    }

    @Test
    fun `a court receipt alone cannot establish case ownership of the account event or statutory reply`() {
        val party = UUID.randomUUID()
        val notice = courtNotice(party, senderBox = "nnn6767")
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first
        val draft = store.draft(id, officer, input())
        val case = ReceiptCaseFixture(db.dataSource, officer.operator.mailboxes).create(notice)
        val scoped = ReplyActor(officer.operator.copy(restrictedCaseId = case.caseId), false, false)
        assertEquals(id, store.detail(id, officer).notificationId)
        assertEquals(draft.replyId, replies.detail(draft.replyId, officer).replyId)
        assertTrue(store.open(scoped, 0).isEmpty())
        assertThrows<ReplyMissing> { store.detail(id, scoped) }
        assertThrows<ReplyMissing> { replies.detail(draft.replyId, scoped) }
        assertTrue(replies.forReceipt(notice, scoped).isEmpty())
        assertTrue(replies.openQueue(scoped, 0).isEmpty())
    }

    @Test
    fun `a restricted court notice hides its obligation from staff without clearance`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "kkk1212", restricted = true)
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first
        assertThrows<ReplyMissing> { store.detail(id, officer) }
        assertThrows<ReplyMissing> { store.draft(id, officer, input()) }
        assertFalse(store.open(officer, 0).any { it.notificationId == id })
        val cleared = actor("cleared-officer", cleared = true)
        assertEquals(id, store.detail(id, cleared).notificationId)
        // Another mailbox's operator does not see it either.
        val elsewhere = ReplyActor(InboxOperator("officer-subject", listOf("isds:other-box")), false, true)
        assertThrows<ReplyMissing> { store.detail(id, elsewhere) }
    }

    @Test
    fun `the database keeps obligations immutable and evidence undeletable`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "lll3434")
        val other = courtNotice(UUID.randomUUID(), senderBox = "mmm5656")
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first
        sqlRefused("UPDATE legal_court_notification SET due_date = due_date + 30 WHERE notification_id = ?", id)
        sqlRefused("UPDATE legal_court_notification SET receipt_id = '$other' WHERE notification_id = ?", id)
        sqlRefused("DELETE FROM legal_court_notification WHERE notification_id = ?", id)
        sqlRefused("DELETE FROM legal_court_notification_trigger WHERE event_id = ?", event)
        sqlRefused("UPDATE legal_court_notification_trigger SET due_date = due_date + 1 WHERE event_id = ?", event)
        // Due 2026-12-17 against "today" 2026-12-20: the sweep escalates it, and escalated_at is set-once.
        store.escalateOverdue()
        assertTrue(store.detail(id, officer).escalatedAt != null)
        sqlRefused(
            "UPDATE legal_court_notification SET escalated_at = now() + interval '1 day' WHERE notification_id = ?",
            id,
        )
    }

    @Test
    fun `unmatched duty is for cleared supervisors only, never drafted, re-matched on attestation`() {
        val party = UUID.randomUUID()
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val placeholder = obligationsFor(event).single().first
        // Never by NULL fall-through: an officer, even cleared, sees no unmatched duty anywhere.
        val clearedOfficer = actor("cleared-officer", cleared = true)
        listOf(officer, clearedOfficer).forEach { who ->
            assertFalse(store.open(who, 0).any { it.notificationId == placeholder })
            assertThrows<ReplyMissing> { store.detail(placeholder, who) }
            assertThrows<ReplyMissing> { store.draft(placeholder, who, input()) }
        }
        // Restricted by default: without legal:restricted the dedicated list is empty too.
        assertTrue(store.unmatched(actor("supervisor-subject"), 0).none { it.notificationId == placeholder })
        val listed = store.unmatched(actor("supervisor-subject", cleared = true), 0).single {
            it.notificationId ==
                placeholder
        }
        assertEquals(CourtNotificationStatus.UNMATCHED, listed.status)
        assertNull(listed.receiptId)
        assertTrue(store.measure().unmatched >= 1)
        store.rematch()
        assertEquals(0, rematchesFor(placeholder), "nothing attested yet: still unmatched")

        val notice = courtNotice(party, senderBox = "nnn7878")
        store.rematch()
        assertTrue(
            store.unmatched(actor("supervisor-subject", cleared = true), 0).none {
                it.notificationId ==
                    placeholder
            },
        )
        val court = obligationsFor(event).single { it.second != null }
        assertEquals(notice, court.second)
        assertEquals(LocalDate.parse("2026-12-17"), court.third)
        assertEquals(1, rematchesFor(placeholder))
        store.rematch()
        assertEquals(2, obligationsFor(event).size, "re-matching is idempotent")
        sqlRefused(
            "UPDATE legal_court_notification SET resolved_at = now() + interval '1 day' WHERE notification_id = ?",
            placeholder,
        )
    }

    @Test
    fun `court notices older than the age limit are not treated as enforcing courts`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "ooo9090")
        val strict = PostgresCourtNotifications(db.dataSource, verifier, replies, clock, CourtNotificationPolicy(30, 0))
        val event = UUID.randomUUID()
        val trigger = CourtNotificationTrigger(
            event,
            CourtNotificationKind.ESTABLISHED,
            UUID.randomUUID(),
            party,
            UUID.randomUUID(),
            null,
            LocalDate.parse("2026-12-17"),
        )
        strict.record(trigger, synthetic = false)
        assertEquals(listOf<UUID?>(null), obligationsFor(event).map { it.second })
    }

    @Test
    fun `an undeliverable or long-pending notice reopens the obligation for a new draft`() {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = "ppp1313")
        courtNotice(party, senderBox = "qqq1414")
        courtNotice(party, senderBox = "rrr1515")
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val (bounced, stale, fresh) = obligationsFor(event).map { it.first }

        sent(bounced, "UNDELIVERABLE")
        assertEquals(CourtNotificationStatus.UNDELIVERED, store.detail(bounced, officer).status)
        store.draft(bounced, officer, input())
        assertEquals(CourtNotificationStatus.DRAFTED, store.detail(bounced, officer).status)

        backdate(sent(stale, "PENDING"), days = 31)
        assertEquals(CourtNotificationStatus.UNDELIVERED, store.detail(stale, officer).status)
        store.draft(stale, officer, input())

        sent(fresh, "PENDING")
        assertEquals(CourtNotificationStatus.SENT, store.detail(fresh, officer).status)
        refused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED) { store.draft(fresh, officer, input()) }
        assertTrue(store.open(officer, 0).any { it.notificationId == bounced }, "still undischarged")
    }

    @Test
    fun `a failed court notice can be replaced and the old reply cannot be requeued`() {
        val (id, failed) = failedCourtNotice("sss1616")
        assertEquals(CourtNotificationStatus.UNDELIVERED, store.detail(id, officer).status)
        assertTrue(replies.openQueue(officer, 0).any { it.replyId == failed.replyId })

        val metrics = ReplyMetrics(null)
        val sla = ReplySla(db.dataSource)
        sla.measure(metrics)
        val before = metrics.value(ReplyMetrics.SEND_FAILED_CURRENT)!!
        val replacement = store.draft(id, officer, input())
        assertEquals(ReplyStatus.DRAFT, replacement.status)
        val supervisor = actor("supervisor").copy(supervisor = true)
        refused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED) {
            replies.requeue(failed.replyId, supervisor, failed.version, "ISDS outage resolved")
        }
        assertEquals(ReplyStatus.SEND_FAILED, replies.detail(failed.replyId, approver).status)
        assertFalse(replies.openQueue(officer, 0).any { it.replyId == failed.replyId })
        sla.measure(metrics)
        assertEquals(before - 1.0, metrics.value(ReplyMetrics.SEND_FAILED_CURRENT))
        assertEquals(2L, count("SELECT count(*) FROM legal_court_notification_reply WHERE notification_id = ?", id))
    }

    @Test
    fun `a supervisor can requeue the latest failed court notice before a replacement is drafted`() {
        val (id, failed) = failedCourtNotice("ttt1717")
        val supervisor = actor("supervisor").copy(supervisor = true)
        val requeued = replies.requeue(failed.replyId, supervisor, failed.version, "ISDS outage resolved")
        assertEquals(failed.replyId, requeued.replyId)
        assertEquals(ReplyStatus.APPROVED, requeued.status)
        assertEquals(CourtNotificationStatus.DRAFTED, store.detail(id, officer).status)
        refused(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED) { store.draft(id, officer, input()) }
        assertEquals(1L, count("SELECT count(*) FROM legal_court_notification_reply WHERE notification_id = ?", id))
    }

    @Test
    fun `replacement and supervisor requeue cannot both succeed on the same obligation`() {
        val (id, failed) = failedCourtNotice("uuu1818")
        val supervisor = actor("supervisor").copy(supervisor = true)
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { pool ->
            val draft = pool.submit<Result<ReplyView>> {
                start.await()
                runCatching { store.draft(id, officer, input()) }
            }
            val requeue = pool.submit<Result<ReplyView>> {
                start.await()
                runCatching { replies.requeue(failed.replyId, supervisor, failed.version, "ISDS outage resolved") }
            }
            start.countDown()
            val results = listOf(draft.get(10, TimeUnit.SECONDS), requeue.get(10, TimeUnit.SECONDS))
            assertEquals(1, results.count { it.isSuccess })
            val refusal = results.single { it.isFailure }.exceptionOrNull() as ReplyRefused
            assertEquals(ReplyRefusal.OBLIGATION_ALREADY_DRAFTED, refusal.refusal)
        }
    }

    private fun failedCourtNotice(senderBox: String): Pair<UUID, ReplyView> {
        val party = UUID.randomUUID()
        courtNotice(party, senderBox = senderBox)
        val event = UUID.randomUUID()
        consumer.consume(established(event, UUID.randomUUID(), party, LocalDate.parse("2026-12-10")))
        val id = obligationsFor(event).single().first
        val draft = store.draft(id, officer, input())
        replies.approve(draft.replyId, approver, draft.version, draft.contentSha256)
        db.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE legal_reply_outbox SET state = 'FAILED' WHERE reply_id = ?").use {
                it.setObject(1, draft.replyId)
                assertEquals(1, it.executeUpdate())
            }
        }
        assertTrue(PostgresReplyOutbox(db.dataSource, "isds:$MAILBOX").markSendFailed(draft.replyId))
        val failed = replies.detail(draft.replyId, approver)
        assertEquals(ReplyStatus.SEND_FAILED, failed.status)
        return id to failed
    }

    private fun sent(notificationId: UUID, deliveryBasis: String): UUID {
        val notice = store.draft(notificationId, officer, input())
        replies.approve(notice.replyId, approver, 0, notice.contentSha256)
        markSent(notice.replyId, deliveryBasis)
        return notice.replyId
    }

    /** sent_at is set-once under the reply guard; the fixture ages it with the guard off. */
    private fun backdate(replyId: UUID, days: Int) = db.dataSource.connection.use { c ->
        c.createStatement().use { it.execute("ALTER TABLE legal_reply DISABLE TRIGGER legal_reply_guard") }
        try {
            c.prepareStatement("UPDATE legal_reply SET sent_at = sent_at - make_interval(days => ?) WHERE reply_id = ?")
                .use {
                    it.setInt(1, days)
                    it.setObject(2, replyId)
                    check(it.executeUpdate() == 1)
                }
        } finally {
            c.createStatement().use { it.execute("ALTER TABLE legal_reply ENABLE TRIGGER legal_reply_guard") }
        }
    }

    private fun rematchesFor(id: UUID): Int = audit(id).count { it == "REMATCH" }

    // ----------------------------------------------------------------------------------------

    private fun established(eventId: UUID, request: UUID, party: UUID, on: LocalDate, tainted: Boolean = false) =
        record(ESTABLISHED, eventId, payload(request, party, "\"establishedOn\":\"$on\""), tainted)

    private fun duplicate(
        eventId: UUID,
        request: UUID,
        party: UUID,
        notifyBy: LocalDate,
        other: UUID = UUID.randomUUID(),
    ) = record(
        "ProtectedAccountDuplicateDetected",
        eventId,
        payload(
            request,
            party,
            "\"otherProtectedAccountId\":\"$other\",\"courtsNotifyBy\":\"$notifyBy\"",
        ),
    )

    private fun payload(request: UUID, party: UUID, extra: String) =
        """{"aggregateId":"$request","partyId":"$party","accountId":"${UUID.randomUUID()}",$extra}"""

    private fun record(type: String, eventId: UUID?, value: String, tainted: Boolean = false) =
        ConsumerRecord<String, String>("openbank.accounts.account.created", 0, 0L, "k", value).apply {
            headers().add(OutboxKafkaHeaders.HEADER_EVENT_TYPE, type.toByteArray())
            eventId?.let { headers().add(OutboxKafkaHeaders.HEADER_EVENT_ID, it.toString().toByteArray()) }
            if (tainted) headers().add(OutboxKafkaHeaders.HEADER_SYNTHETIC, SyntheticTaint.headerValue().toByteArray())
        }

    /** Imports a signed court notice from [senderBox], triages it and attests it for [party]. */
    @Suppress("LongParameterList")
    private fun courtNotice(
        party: UUID,
        senderBox: String,
        trusted: Boolean = true,
        attest: Boolean = true,
        restricted: Boolean = false,
    ): UUID {
        val id = nextId.incrementAndGet().toString()
        val source = pki.sign(TestPki.envelope(id, senderBox = senderBox), trusted = trusted)
        val delivery = pki.sign(TestPki.deliveryXml(id, 4, "2026-12-01T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val outcome = IsdsImport(
            MAILBOX,
            downloads,
            PostgresLegalDeliveryInbox(db.dataSource),
            verifier,
        ).importMessage(id)
        val receiptId = (outcome as LegalDeliveryOutcome.Received).receiptId
        val bases = if (restricted) setOf(LegalBasis.COURT_EXECUTOR, LegalBasis.CRIMINAL_PROCEEDINGS) else COURT
        replies.classify(receiptId, triage, restricted, bases, "court notice §304d(3)")
        if (attest) {
            db.dataSource.connection.use { c ->
                c.prepareStatement(
                    "INSERT INTO legal_court_notice_attestation (receipt_id, debtor_party_id, actor_subject) VALUES (?, ?, ?)",
                ).use {
                    it.setObject(1, receiptId)
                    it.setObject(2, party)
                    it.setString(3, "intake-subject")
                    it.executeUpdate()
                }
            }
        }
        return receiptId
    }

    private fun obligationsFor(eventId: UUID): List<Triple<UUID, UUID?, LocalDate>> =
        db.dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT notification_id, receipt_id, due_date FROM legal_court_notification WHERE event_id = ? ORDER BY created_at",
            ).use {
                it.setObject(1, eventId)
                it.executeQuery().use { r ->
                    buildList {
                        while (r.next()) {
                            add(
                                Triple(
                                    r.getObject(1, UUID::class.java),
                                    r.getObject(2, UUID::class.java),
                                    r.getObject(3, LocalDate::class.java),
                                ),
                            )
                        }
                    }
                }
            }
        }

    private fun markSent(replyId: UUID, deliveryBasis: String) = db.dataSource.connection.use { c ->
        c.prepareStatement(
            "UPDATE legal_reply SET status = 'SENT', isds_message_id = ?, sent_at = now(), delivery_basis = ? " +
                "WHERE reply_id = ?",
        ).use {
            it.setString(1, nextId.incrementAndGet().toString())
            it.setString(2, deliveryBasis)
            it.setObject(3, replyId)
            check(it.executeUpdate() == 1)
        }
    }

    private fun markDelivered(replyId: UUID) = db.dataSource.connection.use { c ->
        c.prepareStatement(
            "UPDATE legal_reply SET delivery_basis = 'ACCEPTED', delivery_final = true WHERE reply_id = ?",
        )
            .use {
                it.setObject(1, replyId)
                check(it.executeUpdate() == 1)
            }
    }

    private fun input(
        basis: LegalBasis = LegalBasis.COURT_EXECUTOR,
        fields: Set<DisclosureField> = setOf(DisclosureField.ACCOUNT_EXISTENCE),
        attachments: List<ReplyAttachment> = listOf(ReplyRulesTest.pdfA("oznameni.pdf")),
        dueDate: LocalDate? = null,
    ) = ReplyDraftInput(
        basis,
        fields,
        false,
        "Oznámení o zřízení chráněného účtu (§304c o.s.ř.)",
        null,
        null,
        null,
        attachments,
        dueDate,
    )

    private fun actor(subject: String, cleared: Boolean = false) = ReplyActor(
        InboxOperator(subject, listOf("isds:$MAILBOX")),
        supervisor = false,
        restrictedClearance = cleared,
        personSub = "sub-$subject",
    )

    private val triage = actor("intake-subject", cleared = true)

    private val baseline = mutableMapOf<String, Double>()

    /** Increase since the start of the current test (tests share one registry). */
    private fun counter(outcome: String): Double = raw(outcome) - baseline.getOrDefault(outcome, 0.0)

    @org.junit.jupiter.api.BeforeEach
    fun snapshot() = CourtNotificationMetrics.OUTCOMES.forEach { baseline[it] = raw(it) }

    private fun raw(outcome: String): Double =
        registry.find(CourtNotificationMetrics.CONSUMED).tag("outcome", outcome).counter()!!.count()

    private fun refused(expected: ReplyRefusal, block: () -> Unit) =
        assertEquals(expected, assertThrows<ReplyRefused>(block).refusal)

    private fun sqlRefused(sql: String, id: UUID) {
        assertThrows<PSQLException>(sql) {
            db.dataSource.connection.use { c ->
                c.prepareStatement(sql).use {
                    it.setObject(1, id)
                    it.executeUpdate()
                }
            }
        }
    }

    private fun count(sql: String, vararg p: Any): Long = db.scalar<Long>(sql, *p)!!

    private fun audit(id: UUID): List<String> = db.dataSource.connection.use { c ->
        c.prepareStatement(
            "SELECT action FROM legal_court_notification_audit WHERE notification_id = ? ORDER BY id",
        ).use {
            it.setObject(1, id)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    private companion object {
        const val ESTABLISHED = "ProtectedAccountEstablished"
        const val MAILBOX = "court-box"
        val COURT = setOf(LegalBasis.COURT_EXECUTOR, LegalBasis.COURT_CIVIL_PROCEEDINGS)

        @Suppress("UNCHECKED_CAST")
        fun instance(
            registry: io.micrometer.core.instrument.MeterRegistry,
        ): Instance<io.micrometer.core.instrument.MeterRegistry> = java.lang.reflect.Proxy.newProxyInstance(
            Instance::class.java.classLoader,
            arrayOf(Instance::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isResolvable" -> true
                "get" -> registry
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Instance<io.micrometer.core.instrument.MeterRegistry>
    }
}
