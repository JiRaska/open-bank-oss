// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.MigratedPostgres
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsAuthMode
import com.openbank.legalprocess.isds.IsdsCallException
import com.openbank.legalprocess.isds.IsdsFailureKind
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsOutbound
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.review.EvidenceFile
import com.openbank.legalprocess.review.InboxOperator
import com.openbank.legalprocess.review.PostgresInboxReview
import com.openbank.legalprocess.review.ReceiptMissing
import com.openbank.legalprocess.worm.EvidenceBackend
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // one real-DB fixture for the whole reply lifecycle, SEND_FAILED included (#18747)
class ReplyWorkflowTest {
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
    private val store = PostgresReplyStore(db.dataSource, verifier, settings)
    private val officer = actor("officer-subject")
    private val approver = actor("approver-subject")
    private val fast = ReplySendTiming(Duration.ofSeconds(30), Duration.ofSeconds(60), maxAttempts = 3)
    private var nextId = AtomicInteger(500)

    @AfterAll
    fun close() = db.close()

    @Test
    fun `maker cannot approve, version and digest are re-checked, and machines never approve`() {
        val reply = draft()
        assertEquals(ReplyStatus.DRAFT, reply.status)
        assertEquals("abc1234", reply.recipientBox)
        assertEquals(RecipientSource.INBOUND_SENDER, reply.recipientSource)
        assertEquals(DueDateSource.CONFIGURED_DEFAULT, reply.dueSource)

        refused(ReplyRefusal.MAKER_IS_CHECKER) { store.approve(reply.replyId, officer, 0, reply.contentSha256) }
        refused(ReplyRefusal.MACHINE_PRINCIPAL) {
            store.approve(reply.replyId, actor("service-account-openbank-services"), 0, reply.contentSha256)
        }
        refused(ReplyRefusal.VERSION_CONFLICT) { store.approve(reply.replyId, approver, 7, reply.contentSha256) }
        refused(ReplyRefusal.CONTENT_CHANGED) { store.approve(reply.replyId, approver, 0, "0".repeat(64)) }
        assertEquals(0L, count("SELECT count(*) FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))

        val approved = store.approve(reply.replyId, approver, 0, reply.contentSha256)
        assertEquals(ReplyStatus.APPROVED, approved.status)
        assertEquals(1, approved.version)
        assertEquals(1L, count("SELECT count(*) FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        refused(ReplyRefusal.NOT_A_DRAFT) {
            store.approve(reply.replyId, actor("second-approver"), 1, reply.contentSha256)
        }
        assertEquals(listOf("CREATE", "APPROVE"), audit(reply.replyId))
    }

    @Test
    fun `concurrent approvals of one draft produce exactly one approval and one outbox row`() {
        val reply = draft()
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val results = (1..4).map { n ->
            pool.submit<Boolean> {
                start.await()
                runCatching { store.approve(reply.replyId, actor("approver-$n"), 0, reply.contentSha256) }.isSuccess
            }
        }
        start.countDown()
        assertEquals(1, results.count { it.get(20, TimeUnit.SECONDS) })
        pool.shutdown()
        assertEquals(1L, count("SELECT count(*) FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
    }

    @Test
    fun `the database refuses self-approval, content edits, backward status and deletes`() {
        val reply = draft()
        // Negative case for the CHECK constraint below the application.
        sqlRefused(
            "UPDATE legal_reply SET status = 'APPROVED', approver_subject = maker_subject, approved_at = now() " +
                "WHERE reply_id = ?",
            reply.replyId,
        )
        sqlRefused("UPDATE legal_reply SET annotation = 'changed' WHERE reply_id = ?", reply.replyId)
        sqlRefused("UPDATE legal_reply SET recipient_box = 'zzz9999' WHERE reply_id = ?", reply.replyId)
        sqlRefused("DELETE FROM legal_reply WHERE reply_id = ?", reply.replyId)
        sqlRefused("UPDATE legal_reply_attachment SET content = 'x'::bytea WHERE reply_id = ?", reply.replyId)
        val restricted = draft(LegalBasis.CRIMINAL_PROCEEDINGS, restricted = true, cleared = true)
        // Tipping-off class cannot be lowered.
        sqlRefused("UPDATE legal_reply SET restricted = false WHERE reply_id = ?", restricted.replyId)
        store.withdraw(reply.replyId, officer, 0)
        sqlRefused("UPDATE legal_reply SET status = 'DRAFT' WHERE reply_id = ?", reply.replyId)
    }

    @Test
    fun `triage, not the maker, decides the basis and the tipping-off class`() {
        // Unclassified receipt: fail closed.
        val untriaged = receipt(classify = false)
        refused(ReplyRefusal.UNCLASSIFIED) { store.create(untriaged, officer, input(), null) }

        // A police request triaged restricted cannot be answered as an unrestricted executor reply.
        val police = receipt(restrictedTriage = true)
        val cleared = actor("officer-subject", cleared = true)
        refused(ReplyRefusal.BASIS_NOT_ALLOWED) {
            store.create(police, cleared, input(LegalBasis.COURT_EXECUTOR), null)
        }
        // Without clearance the restricted receipt does not exist, whatever the draft asks for.
        assertThrows<ReplyMissing> {
            store.create(police, officer, input(LegalBasis.CRIMINAL_PROCEEDINGS, restricted = true), null)
        }
        assertThrows<ReplyMissing> {
            store.create(police, officer, input(LegalBasis.COURT_EXECUTOR), null)
        }
        // Lowering the triage is refused by the store and by the database.
        refused(ReplyRefusal.CLASSIFICATION_INVALID) {
            store.classify(police, triage, false, setOf(LegalBasis.COURT_EXECUTOR), "downgrade")
        }
        sqlRefused(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES (?, false, ARRAY['TAX_ADMINISTRATION'], 'x', 'someone')",
            police,
        )
        // A criminal basis can never be triaged unrestricted, even on a fresh receipt.
        sqlRefused(
            "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, classified_by) " +
                "VALUES (?, false, ARRAY['CRIMINAL_PROCEEDINGS'], 'x', 'someone')",
            untriaged,
        )

        // A restricted triage with a non-criminal basis is inherited: the maker's false is raised.
        val taxSecret = receipt(classify = false)
        store.classify(taxSecret, triage, true, setOf(LegalBasis.TAX_ADMINISTRATION), "tax request flagged no-notice")
        val inherited = store.create(taxSecret, cleared, input(LegalBasis.TAX_ADMINISTRATION, restricted = false), null)
        assertTrue(inherited.restricted)

        // Basis outside triage (widening) is refused; the classifier cannot draft on their own triage.
        val tax = receipt(classify = false)
        store.classify(tax, triage, false, setOf(LegalBasis.TAX_ADMINISTRATION), "tax request")
        refused(ReplyRefusal.BASIS_NOT_ALLOWED) {
            store.create(tax, officer, input(LegalBasis.COURT_CIVIL_PROCEEDINGS), null)
        }
        refused(ReplyRefusal.CLASSIFIER_IS_MAKER) {
            store.create(tax, triage, input(LegalBasis.TAX_ADMINISTRATION), null)
        }

        // Reclassification after drafting blocks the approval.
        val draft = store.create(tax, officer, input(LegalBasis.TAX_ADMINISTRATION), null)
        store.classify(tax, triage, true, setOf(LegalBasis.TAX_ADMINISTRATION), "now no-notice")
        refused(ReplyRefusal.RECLASSIFIED) {
            store.approve(draft.replyId, actor("approver-subject", cleared = true), 0, draft.contentSha256)
        }
    }

    @Test
    fun `triage is four-eyes too and a later restriction hides earlier drafts`() {
        // A machine principal cannot triage.
        val r = receipt(classify = false)
        val machine = actor("service-account-openbank-services", cleared = true)
        refused(ReplyRefusal.MACHINE_PRINCIPAL) {
            store.classify(r, machine, false, setOf(LegalBasis.TAX_ADMINISTRATION), "x")
        }
        // An EARLIER (not latest) classifier still cannot make the reply, nor can any classifier approve it.
        store.classify(r, actor("officer-subject"), false, setOf(LegalBasis.TAX_ADMINISTRATION), "first look")
        store.classify(r, triage, false, setOf(LegalBasis.TAX_ADMINISTRATION), "confirmed")
        refused(ReplyRefusal.CLASSIFIER_IS_MAKER) {
            store.create(r, officer, input(LegalBasis.TAX_ADMINISTRATION), null)
        }
        val draft = store.create(r, actor("other-officer"), input(LegalBasis.TAX_ADMINISTRATION), null)
        refused(ReplyRefusal.CLASSIFIER_IS_CHECKER) {
            store.approve(draft.replyId, actor("intake-subject", cleared = true), 0, draft.contentSha256)
        }

        // Reclassified to restricted: the existing unrestricted draft disappears for non-cleared readers.
        assertEquals(draft.replyId, store.detail(draft.replyId, approver).replyId)
        store.classify(r, triage, true, setOf(LegalBasis.TAX_ADMINISTRATION), "now no-notice")
        assertThrows<ReplyMissing> { store.detail(draft.replyId, approver) }
        assertTrue(store.openQueue(approver, 0).none { it.replyId == draft.replyId })
        assertTrue(store.detail(draft.replyId, actor("cleared-reader", cleared = true)).restricted)
    }

    @Test
    fun `maker, classifier and checker are compared by username and by sub`() {
        val reply = draft()
        fun approveAs(who: ReplyActor) = store.approve(reply.replyId, who, 0, reply.contentSha256)
        // The same person under a changed username, and another person who received the former username.
        refused(ReplyRefusal.MAKER_IS_CHECKER) { approveAs(actor("renamed-officer", sub = "sub-officer-subject")) }
        refused(ReplyRefusal.MAKER_IS_CHECKER) { approveAs(actor("officer-subject", sub = "sub-newcomer")) }
        refused(ReplyRefusal.CLASSIFIER_IS_CHECKER) { approveAs(actor("renamed-intake", sub = "sub-intake-subject")) }
        refused(ReplyRefusal.CLASSIFIER_IS_CHECKER) { approveAs(actor("intake-subject", sub = "sub-newcomer")) }
        refused(ReplyRefusal.MACHINE_PRINCIPAL) { approveAs(actor("approver-subject", sub = null)) }
        refused(ReplyRefusal.CLASSIFIER_IS_MAKER) {
            store.create(reply.receiptId, actor("renamed-intake", sub = "sub-intake-subject"), input(), null)
        }
        refused(ReplyRefusal.MACHINE_PRINCIPAL) {
            store.create(reply.receiptId, actor("officer-subject", sub = null), input(), null)
        }
        refused(ReplyRefusal.MACHINE_PRINCIPAL) {
            store.classify(reply.receiptId, actor("intake-subject", sub = null), false, OPEN_BASES, "no sub")
        }
        // Below the application: the CHECK, and the maker's frozen sub.
        sqlRefused(
            "UPDATE legal_reply SET status = 'APPROVED', approver_subject = 'x', approver_sub = maker_sub, " +
                "approved_at = now() WHERE reply_id = ?",
            reply.replyId,
        )
        sqlRefused("UPDATE legal_reply SET maker_sub = 'sub-else' WHERE reply_id = ?", reply.replyId)

        assertEquals(ReplyStatus.APPROVED, approveAs(approver).status)
        assertEquals(
            "sub-officer-subject|sub-approver-subject",
            text("SELECT maker_sub || '|' || approver_sub FROM legal_reply WHERE reply_id = ?", reply.replyId),
        )
        sqlRefused("UPDATE legal_reply SET approver_sub = 'sub-else' WHERE reply_id = ?", reply.replyId)
    }

    @Test
    fun `a draft recorded without a sub is never approved, only withdrawn and drafted again`() {
        val legacy = draft()
        withoutGuards("legal_reply", "UPDATE legal_reply SET maker_sub = NULL WHERE reply_id = ?", legacy.replyId)
        refused(ReplyRefusal.MAKER_IS_CHECKER) {
            store.approve(legacy.replyId, approver, 0, legacy.contentSha256)
        }
        refused(ReplyRefusal.NOT_MAKER) { store.withdraw(legacy.replyId, approver, 0) }
        assertEquals(ReplyStatus.WITHDRAWN, store.withdraw(legacy.replyId, officer, 0).status)

        val again = store.create(legacy.receiptId, officer, input(), null)
        // A recorded sub decides who the maker is, so a former username alone withdraws nothing.
        refused(ReplyRefusal.NOT_MAKER) {
            store.withdraw(again.replyId, actor("officer-subject", sub = "sub-newcomer"), 0)
        }
        assertEquals(
            ReplyStatus.APPROVED,
            store.approve(again.replyId, approver, 0, again.contentSha256).status,
        )
    }

    @Test
    fun `nothing is copied from a withdrawn draft and the new reply is judged by its own maker`() {
        val second = actor("second-officer")
        // The same with and without the first maker's sub.
        listOf(true, false).forEach { identified ->
            val first = draft()
            if (!identified) {
                withoutGuards(
                    "legal_reply",
                    "UPDATE legal_reply SET maker_sub = NULL WHERE reply_id = ?",
                    first.replyId,
                )
            }
            store.withdraw(first.replyId, officer, 0)
            val content = ReplyDraftInput(
                LegalBasis.COURT_EXECUTOR,
                setOf(DisclosureField.ACCOUNT_BALANCE),
                false,
                "Nové sdělení",
                null,
                null,
                null,
                listOf(ReplyRulesTest.pdfA("nova.pdf")),
                first.dueDate.plusDays(1),
            )
            val again = store.create(first.receiptId, second, content, null)
            assertEquals(
                listOf("Nové sdělení", null, null, null, first.dueDate.plusDays(1), listOf("nova.pdf")),
                listOf(
                    again.annotation,
                    again.toHands,
                    again.recipientRefNumber,
                    again.senderRefNumber,
                    again.dueDate,
                    again.attachments.map { it.fileName },
                ),
            )
            assertTrue(again.contentSha256 != first.contentSha256)
            refused(ReplyRefusal.MAKER_IS_CHECKER) { store.approve(again.replyId, second, 0, again.contentSha256) }
            // The withdrawn draft itself can never be approved, nor other content under its digest.
            refused(if (identified) ReplyRefusal.NOT_A_DRAFT else ReplyRefusal.MAKER_IS_CHECKER) {
                store.approve(first.replyId, approver, 1, first.contentSha256)
            }
            refused(ReplyRefusal.CONTENT_CHANGED) { store.approve(again.replyId, officer, 0, first.contentSha256) }
            assertEquals(
                ReplyStatus.APPROVED,
                store.approve(again.replyId, officer, 0, again.contentSha256).status,
            )
        }
    }

    @Test
    fun `the same content submitted again belongs to whoever submitted it`() {
        val first = draft()
        store.withdraw(first.replyId, officer, 0)
        val second = actor("second-officer")
        val again = store.create(first.receiptId, second, input(), null)
        // The digest covers the content only, not the reply or its maker.
        assertEquals(first.contentSha256, again.contentSha256)
        assertEquals("second-officer", again.makerSubject)
        refused(ReplyRefusal.MAKER_IS_CHECKER) { store.approve(again.replyId, second, 0, again.contentSha256) }
        refused(ReplyRefusal.NOT_A_DRAFT) { store.approve(first.replyId, approver, 1, first.contentSha256) }
        assertEquals(ReplyStatus.APPROVED, store.approve(again.replyId, officer, 0, again.contentSha256).status)
    }

    @Test
    fun `a triage recorded without a sub counts as none until an identified person triages again`() {
        val reply = draft()
        withoutGuards(
            "legal_receipt_classification",
            "UPDATE legal_receipt_classification SET classified_by_sub = NULL WHERE receipt_id = ?",
            reply.receiptId,
        )
        refused(ReplyRefusal.UNCLASSIFIED) { store.create(reply.receiptId, officer, input(), null) }
        refused(ReplyRefusal.UNCLASSIFIED) { store.approve(reply.replyId, approver, 0, reply.contentSha256) }
        store.classify(reply.receiptId, actor("second-intake", cleared = true), false, OPEN_BASES, "triaged again")
        // The earlier classifier is still excluded, by the one identifier that was recorded.
        refused(ReplyRefusal.CLASSIFIER_IS_CHECKER) {
            store.approve(reply.replyId, actor("intake-subject"), 0, reply.contentSha256)
        }
        assertEquals(
            ReplyStatus.APPROVED,
            store.approve(reply.replyId, approver, 0, reply.contentSha256).status,
        )
    }

    @Test
    fun `a maker who triages the receipt afterwards cannot have the reply approved`() {
        val reply = draft()
        store.classify(
            reply.receiptId,
            actor("renamed-officer", cleared = true, sub = "sub-officer-subject"),
            false,
            OPEN_BASES,
            "triaged after drafting",
        )
        refused(ReplyRefusal.CLASSIFIER_IS_MAKER) { store.approve(reply.replyId, approver, 0, reply.contentSha256) }
    }

    @Test
    fun `an approval waits for a triage in progress and compares its triager`() {
        val reply = draft()
        val pool = Executors.newSingleThreadExecutor()
        try {
            db.dataSource.connection.use { triage ->
                triage.autoCommit = false
                triage.run("SELECT 1 FROM legal_delivery_inbox WHERE receipt_id = ? FOR UPDATE", reply.receiptId)
                triage.run(
                    "INSERT INTO legal_receipt_classification (receipt_id, restricted, allowed_bases, reason, " +
                        "classified_by, triager_sub, classified_by_sub) SELECT receipt_id, restricted, " +
                        "allowed_bases, 'triaged again', 'approver-subject', 'sub-approver-subject', " +
                        "'sub-approver-subject' " +
                        "FROM legal_receipt_classification WHERE receipt_id = ? ORDER BY id DESC LIMIT 1",
                    reply.receiptId,
                )
                val approval = pool.submit<Throwable?> {
                    runCatching { store.approve(reply.replyId, approver, 0, reply.contentSha256) }.exceptionOrNull()
                }
                val deadline = Instant.now().plusSeconds(20)
                while (!approval.isDone && count(LOCK_WAITERS) == 0L && Instant.now().isBefore(deadline)) {
                    Thread.sleep(20)
                }
                triage.commit()
                val refusal = approval.get(20, TimeUnit.SECONDS)
                assertEquals(ReplyRefusal.CLASSIFIER_IS_CHECKER, (refusal as? ReplyRefused)?.refusal)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `an older triage is matched by its triager sub under a changed username`() {
        val reply = draft()
        withoutGuards(
            "legal_receipt_classification",
            "UPDATE legal_receipt_classification SET triager_sub = classified_by_sub, classified_by_sub = NULL " +
                "WHERE receipt_id = ?",
            reply.receiptId,
        )
        store.classify(reply.receiptId, actor("second-intake", cleared = true), false, OPEN_BASES, "triaged again")
        val renamed = actor("renamed-intake", sub = "sub-intake-subject")
        refused(ReplyRefusal.CLASSIFIER_IS_CHECKER) { store.approve(reply.replyId, renamed, 0, reply.contentSha256) }
        refused(ReplyRefusal.CLASSIFIER_IS_MAKER) { store.create(reply.receiptId, renamed, input(), null) }
        assertEquals(
            ReplyStatus.APPROVED,
            store.approve(reply.replyId, approver, 0, reply.contentSha256).status,
        )
    }

    @Test
    fun `the due date is bounded and part of the approved digest`() {
        // Delivered by fiction: legal delivery date 2026-01-15, independent of the day the test runs.
        val start = receipt(deliveryStatus = 5, deliveredAt = "2026-01-05T10:00:00+01:00")
        val legal = java.time.LocalDate.parse("2026-01-15")
        refused(ReplyRefusal.DUE_DATE_INVALID) {
            store.create(start, officer, input(dueDate = legal.minusDays(1)), null)
        }
        refused(ReplyRefusal.DUE_DATE_INVALID) {
            store.create(start, officer, input(dueDate = legal.plusDays(181)), null)
        }
        store.create(start, officer, input(dueDate = legal.plusDays(180)), null)
        val a = store.create(start, officer, input(dueDate = legal.plusDays(5)), null)
        val b = store.create(start, officer, input(dueDate = legal.plusDays(6)), null)
        assertTrue(a.contentSha256 != b.contentSha256, "the due date is not covered by the digest")
    }

    @Test
    fun `an internal failure parks the reply FAILED and never calls ISDS`() {
        val reply = approved(box(9))
        val isds = FakeIsds()
        val broken = object : com.openbank.legalprocess.worm.EvidenceObjectStore {
            override val storageEnforcedImmutability = true

            override fun put(key: String, bytes: ByteArray, retainUntil: java.time.LocalDate) = error("store down")

            override fun get(key: String, expectedSha256: String): ByteArray? = null
        }
        val w = ReplySendWorker(
            PostgresReplyOutbox(db.dataSource, "isds:${box(9)}"),
            isds,
            broken,
            EvidenceBackend.POSTGRES,
            verifier,
            ReplyMetrics(null),
            10,
            "legal-reply-10y",
            fast,
        )
        assertEquals(1, w.drain(5))
        assertEquals(0, isds.created.size)
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        assertEquals(
            "INTERNAL",
            text("SELECT last_failure_kind FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId),
        )
    }

    @Test
    fun `case reads exclude a receipt shared with a historical revision before paging and downloads`() {
        val cases = ReceiptCaseFixture(db.dataSource, MAILBOXES)
        val inbox = PostgresInboxReview(db.dataSource, verifier)
        val reply = draft(restricted = true, cleared = true)
        val first = cases.create(reply.receiptId)
        val reader = InboxOperator("case-reader", MAILBOXES, restrictedCaseId = first.caseId)
        val scoped = ReplyActor(reader, supervisor = false, restrictedClearance = false)
        assertEquals(listOf(reply.receiptId), inbox.list(reader, 0).map { it.receiptId })
        assertEquals(reply.replyId, store.detail(reply.replyId, scoped).replyId)
        assertTrue(inbox.original(reply.receiptId, reader, EvidenceFile.MESSAGE).isNotEmpty())
        assertTrue(store.attachment(reply.replyId, reply.attachments.single().position, scoped).second.isNotEmpty())

        val replacement = receipt()
        cases.replaceEvidence(first, replacement)
        assertEquals(reply.replyId, store.forReceipt(reply.receiptId, scoped).single().replyId)
        // The current reference now names only the second case. The first timeline still contains it.
        val second = cases.create(reply.receiptId)
        val other = InboxOperator("other-reader", MAILBOXES, restrictedCaseId = second.caseId)
        assertEquals(listOf(replacement), inbox.list(reader, 0).map { it.receiptId })
        for (operator in listOf(reader, other)) {
            val actor = ReplyActor(operator, supervisor = false, restrictedClearance = false)
            assertThrows<ReceiptMissing> { inbox.original(reply.receiptId, operator, EvidenceFile.MESSAGE) }
            assertThrows<ReplyMissing> { store.detail(reply.replyId, actor) }
            assertThrows<ReplyMissing> { store.attachment(reply.replyId, reply.attachments.single().position, actor) }
            assertTrue(store.forReceipt(reply.receiptId, actor).isEmpty())
            assertTrue(store.openQueue(actor, 0).isEmpty())
        }
        assertEquals(reply.replyId, store.detail(reply.replyId, actor("native-reader", cleared = true)).replyId)
    }

    @Test
    fun `scope, recipient pinning and restricted visibility are enforced on create and read`() {
        refused(ReplyRefusal.SCOPE_EXCEEDED) {
            draft(fields = setOf(DisclosureField.SAFE_DEPOSIT_BOX))
        }
        refused(ReplyRefusal.RESTRICTED_BASIS_NOT_RESTRICTED) {
            draft(LegalBasis.CRIMINAL_PROCEEDINGS, restricted = false)
        }
        assertThrows<ReplyMissing> { draft(LegalBasis.CRIMINAL_PROCEEDINGS, restricted = true) }
        // Raising an ordinary receipt to restricted reveals nothing, so that refusal names its reason.
        refused(ReplyRefusal.RESTRICTED_CLEARANCE) { draft(restricted = true) }

        // Unverified inbound original: no pinned sender, so only a supervisor override can address it.
        val unverified = receipt(trusted = false)
        refused(ReplyRefusal.RECIPIENT_UNPINNED) { store.create(unverified, officer, input(), null) }
        refused(ReplyRefusal.RECIPIENT_UNPINNED) {
            store.create(unverified, officer, input(), RecipientOverride("zzz9999", "confirmed"))
        }
        val supervisor =
            actor("supervisor-subject", cleared = false).copy(supervisor = true)
        val overridden = store.create(
            unverified,
            supervisor,
            input(),
            RecipientOverride("zzz9999", "confirmed by phone"),
        )
        assertEquals(RecipientSource.SUPERVISOR_OVERRIDE, overridden.recipientSource)
        assertEquals(listOf("CREATE", "RECIPIENT_OVERRIDE"), audit(overridden.replyId))

        val secret = draft(LegalBasis.CRIMINAL_PROCEEDINGS, restricted = true, cleared = true)
        assertThrows<ReplyMissing> { store.detail(secret.replyId, approver) }
        assertTrue(store.openQueue(approver, 0).none { it.replyId == secret.replyId })
        assertTrue(store.openQueue(actor("cleared-reader", cleared = true), 0).any { it.replyId == secret.replyId })
        // A reader of another mailbox sees nothing at all.
        val stranger = ReplyActor(InboxOperator("stranger", listOf("isds:other-box")), false, true)
        assertThrows<ReplyMissing> { store.detail(secret.replyId, stranger) }
    }

    @Test
    fun `exactly one ISDS message under concurrent workers, and no connection is held during the call`() {
        val reply = approved(box(1))
        val isds = FakeIsds()
        val pool = Executors.newFixedThreadPool(3)
        val runs = (1..3).map { pool.submit<Int> { worker(isds, box(1)).drain(5) } }
        runs.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, isds.created.size)
        val sent = store.detail(reply.replyId, approver)
        assertEquals(ReplyStatus.SENT, sent.status)
        assertEquals(isds.created.single(), sent.isdsMessageId)
        assertEquals(listOf("STARTED", "ACCEPTED"), attempts(reply.replyId))
        assertEquals(0, worker(isds, box(1)).drain(5))
        // The exact request bytes are WORM evidence, hashed at STARTED.
        assertEquals(
            count(
                "SELECT count(*) FROM legal_worm_object WHERE object_key = ?",
                "replies/${reply.replyId}/request.xml",
            ),
            1L,
        )
    }

    @Test
    fun `a send whose outcome was lost is recovered from ISDS, never sent twice`() {
        val reply = approved(box(2))
        val isds = FakeIsds()
        // ISDS accepts, then the response is lost (timeout after acceptance).
        isds.failAfterAccept = true
        worker(isds, box(2)).drain(1)
        assertEquals(1, isds.created.size)
        assertEquals(ReplyStatus.APPROVED, store.detail(reply.replyId, approver).status)
        makeDue(reply.replyId)
        isds.failAfterAccept = false
        worker(isds, box(2)).drain(1)
        assertEquals(1, isds.created.size, "the reply was sent twice")
        assertEquals(ReplyStatus.SENT, store.detail(reply.replyId, approver).status)
        assertEquals(listOf("STARTED", "FAILED", "RECOVERED"), attempts(reply.replyId))
    }

    @Test
    fun `negative - when ISDS really did not accept, reconciliation finds nothing and the retry sends`() {
        val reply = approved(box(3))
        val isds = FakeIsds()
        isds.failBeforeAccept = true
        worker(isds, box(3)).drain(1)
        assertEquals(0, isds.created.size)
        makeDue(reply.replyId)
        isds.failBeforeAccept = false
        worker(isds, box(3)).drain(1)
        assertEquals(1, isds.created.size)
        assertEquals(listOf("STARTED", "FAILED", "NOT_FOUND", "STARTED", "ACCEPTED"), attempts(reply.replyId))
    }

    @Test
    fun `a truncated sent-message scan never licenses a resend and the row parks FAILED`() {
        val reply = approved(box(7))
        val isds = FakeIsds()
        isds.failBeforeAccept = true
        worker(isds, box(7)).drain(1)
        isds.failBeforeAccept = false
        isds.truncatedScan = true
        repeat(3) {
            makeDue(reply.replyId)
            worker(isds, box(7)).drain(1)
        }
        assertEquals(0, isds.created.size, "a resend happened on an incomplete scan")
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        assertEquals(listOf("STARTED", "FAILED", "FAILED", "FAILED"), attempts(reply.replyId))
        // Control: the same history with a COMPLETE scan that finds nothing does resend (see the
        // negative test above), so it is the truncation, not the history, that stops it.
    }

    @Test
    fun `an unverified or mismatched signed sent copy is kept aside and never recorded as the copy`() {
        val reply = approved(box(8))
        val isds = FakeIsds()
        val w = worker(isds, box(8))
        w.drain(1)
        isds.sentCopy = { pki.sign(TestPki.envelope(it), trusted = false) }
        w.archiveSent(5)
        assertNull(db.scalar<String>("SELECT signed_message_key FROM legal_reply WHERE reply_id = ?", reply.replyId))
        isds.sentCopy = { pki.sign(TestPki.envelope("999999")) }
        w.archiveSent(5)
        assertNull(db.scalar<String>("SELECT signed_message_key FROM legal_reply WHERE reply_id = ?", reply.replyId))
        assertEquals(
            2L,
            count(
                "SELECT count(*) FROM legal_worm_object WHERE object_key LIKE ?",
                "replies/${reply.replyId}/sent-unverified-%",
            ),
        )
        // The missing copy is visible to the SLA measurement, so the alert can see a reply stuck here.
        val missing = ReplyMetrics(null)
        ReplySla(db.dataSource).measure(missing)
        assertTrue(missing.value(ReplyMetrics.MISSING_SIGNED_COPY_AGE)!! > 0.0)
        // Positive control: a verified copy naming this message is recorded.
        isds.sentCopy = { pki.sign(TestPki.envelope(it)) }
        assertEquals(1, w.archiveSent(5))
        assertEquals(
            "replies/${reply.replyId}/sent.zfo",
            text("SELECT signed_message_key FROM legal_reply WHERE reply_id = ?", reply.replyId),
        )
    }

    @Test
    fun `a held lease blocks a second claim and repeated failures park the row as FAILED`() {
        val reply = approved(box(4))
        val outbox = PostgresReplyOutbox(db.dataSource, "isds:${box(4)}")
        val claim = outbox.claim(Duration.ofMinutes(5), Duration.ofMinutes(10))!!
        assertEquals(reply.replyId, claim.replyId)
        makeDue(reply.replyId)
        assertNull(outbox.claim(Duration.ofMinutes(5), Duration.ofMinutes(10)), "a live lease was taken over")
        outbox.recordFailure(claim, "AUTH", Duration.ZERO, maxAttempts = 1)
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
    }

    @Test
    fun `a parked reply with no ISDS copy becomes SEND_FAILED, is counted, and can be redrafted`() {
        val reply = approved(box(11))
        val isds = FakeIsds()
        isds.failBeforeAccept = true
        repeat(3) {
            makeDue(reply.replyId)
            worker(isds, box(11)).drain(1)
        }
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        assertEquals(ReplyStatus.APPROVED, store.detail(reply.replyId, approver).status)
        assertEquals(1, worker(isds, box(11)).settleParked(5))
        val failed = store.detail(reply.replyId, approver)
        assertEquals(ReplyStatus.SEND_FAILED, failed.status)
        assertNull(failed.isdsMessageId)
        assertTrue(failed.sendFailedAt != null)
        assertTrue("SEND_FAILED" in audit(reply.replyId))
        assertEquals(0, isds.created.size)
        // Settled once: a second pass finds nothing left to settle.
        assertEquals(0, worker(isds, box(11)).settleParked(5))
        val measured = ReplyMetrics(null)
        ReplySla(db.dataSource).measure(measured)
        assertTrue(measured.value(ReplyMetrics.SEND_FAILED_CURRENT)!! >= 1.0)
        // A replacement reply can be drafted on the same receipt.
        val redraft = store.create(failed.receiptId, officer, input(), null)
        assertEquals(ReplyStatus.DRAFT, redraft.status)
    }

    @Test
    fun `negative - a parked reply ISDS did accept is recovered as SENT and never becomes SEND_FAILED`() {
        val reply = approved(box(12))
        val isds = FakeIsds()
        isds.failAfterAccept = true
        worker(isds, box(12)).drain(1)
        isds.truncatedScan = true
        repeat(2) {
            makeDue(reply.replyId)
            worker(isds, box(12)).drain(1)
        }
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        // A scan that cannot answer leaves it APPROVED; nothing is declared failed on a guess.
        worker(isds, box(12)).settleParked(5)
        assertEquals(ReplyStatus.APPROVED, store.detail(reply.replyId, approver).status)
        isds.truncatedScan = false
        worker(isds, box(12)).settleParked(5)
        val settled = store.detail(reply.replyId, approver)
        assertEquals(ReplyStatus.SENT, settled.status)
        assertEquals(isds.created.single(), settled.isdsMessageId)
        assertTrue("SEND_FAILED" !in audit(reply.replyId))
    }

    @Test
    fun `a SEND_FAILED reply whose receipt was since reclassified restricted cannot be requeued`() {
        val reply = approved(box(14))
        val outbox = PostgresReplyOutbox(db.dataSource, "isds:${box(14)}")
        outbox.recordFailure(outbox.claim(Duration.ofMinutes(5), Duration.ofMinutes(10))!!, "AUTH", Duration.ZERO, 1)
        assertEquals(1, worker(FakeIsds(), box(14)).settleParked(5))
        store.classify(
            reply.receiptId,
            triage,
            true,
            RESTRICTED_BASES + LegalBasis.COURT_EXECUTOR,
            "now a police matter",
        )
        val supervisor = actor("supervisor-subject", cleared = true).copy(supervisor = true)
        val version = store.detail(reply.replyId, supervisor).version
        refused(ReplyRefusal.RECLASSIFIED) { store.requeue(reply.replyId, supervisor, version, "retry") }
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
        assertEquals(0L, count("SELECT count(*) FROM legal_reply_requeue WHERE reply_id = ?", reply.replyId))
    }

    @Test
    fun `one parked reply that throws does not stop the others, nor archive and delivery tracking`() {
        val mailbox = box(15)
        val isds = FakeIsds()
        val sent = approved(mailbox)
        worker(isds, mailbox).drain(1)
        assertEquals(ReplyStatus.SENT, store.detail(sent.replyId, approver).status)
        val first = approved(mailbox)
        val second = approved(mailbox)
        isds.failBeforeAccept = true
        listOf(first, second).forEach { reply ->
            repeat(3) {
                makeDue(reply.replyId)
                worker(isds, mailbox).drain(1)
            }
        }
        isds.failBeforeAccept = false
        assertEquals(
            2L,
            count(
                "SELECT count(*) FROM legal_reply_outbox WHERE state = 'FAILED' AND reply_id IN (?, ?)",
                first.replyId,
                second.replyId,
            ),
        )
        isds.scanBombs = 1
        val dmId = currentId(sent.replyId)
        isds.delivery = pki.sign(TestPki.deliveryXml(dmId, 4, "2026-12-02T10:00:00+01:00", null))
        worker(isds, mailbox).followUp(20)
        // The first parked reply hit the bomb and stays APPROVED; the second still settles.
        assertEquals(ReplyStatus.APPROVED, store.detail(first.replyId, approver).status)
        assertEquals(ReplyStatus.SEND_FAILED, store.detail(second.replyId, approver).status)
        // ...and the rest of the pass still ran: the sent reply got its signed copy and a delivery event.
        assertEquals(
            "replies/${sent.replyId}/sent.zfo",
            text("SELECT signed_message_key FROM legal_reply WHERE reply_id = ?", sent.replyId),
        )
        assertTrue(count("SELECT count(*) FROM legal_reply_delivery_event WHERE reply_id = ?", sent.replyId) >= 1)
    }

    @Test
    fun `a SEND_FAILED reply whose basis triage no longer allows cannot be requeued`() {
        val reply = approved(box(16))
        val outbox = PostgresReplyOutbox(db.dataSource, "isds:${box(16)}")
        outbox.recordFailure(outbox.claim(Duration.ofMinutes(5), Duration.ofMinutes(10))!!, "AUTH", Duration.ZERO, 1)
        assertEquals(1, worker(FakeIsds(), box(16)).settleParked(5))
        // Still unrestricted, but the executor basis the reply cites is no longer allowed.
        store.classify(reply.receiptId, triage, false, setOf(LegalBasis.TAX_ADMINISTRATION), "tax office only")
        val supervisor = actor("supervisor-subject", cleared = false).copy(supervisor = true)
        val version = store.detail(reply.replyId, supervisor).version
        refused(ReplyRefusal.RECLASSIFIED) { store.requeue(reply.replyId, supervisor, version, "retry") }
        assertEquals("FAILED", text("SELECT state FROM legal_reply_outbox WHERE reply_id = ?", reply.replyId))
    }

    @Test
    fun `the database refuses SEND_FAILED unless the outbox is FAILED, and a requeue unless it is PENDING`() {
        val reply = approved(box(13))
        sqlRefused(
            "UPDATE legal_reply SET status = 'SEND_FAILED', send_failed_at = now() WHERE reply_id = ?",
            reply.replyId,
        )
        val outbox = PostgresReplyOutbox(db.dataSource, "isds:${box(13)}")
        outbox.recordFailure(outbox.claim(Duration.ofMinutes(5), Duration.ofMinutes(10))!!, "AUTH", Duration.ZERO, 1)
        assertTrue(outbox.markSendFailed(reply.replyId))
        assertTrue(!outbox.markSendFailed(reply.replyId), "settled twice")
        sqlRefused("UPDATE legal_reply SET status = 'APPROVED' WHERE reply_id = ?", reply.replyId)
        sqlRefused("UPDATE legal_reply SET status = 'SENT' WHERE reply_id = ?", reply.replyId)
        sqlRefused(
            "UPDATE legal_reply SET send_failed_at = send_failed_at - interval '1 day' WHERE reply_id = ?",
            reply.replyId,
        )
        val supervisor = actor("supervisor-subject", cleared = false).copy(supervisor = true)
        val failed = store.detail(reply.replyId, supervisor)
        val requeued = store.requeue(reply.replyId, supervisor, failed.version, "ISDS outage resolved")
        assertEquals(failed.sendFailedAt, requeued.sendFailedAt)
        sqlRefused("UPDATE legal_reply SET send_failed_at = NULL WHERE reply_id = ?", reply.replyId)
    }

    @Test
    fun `sent and received evidence are archived and the delivery receipt is appended`() {
        val reply = approved(box(5))
        val isds = FakeIsds()
        val counting = ReplyCountingDataSource(db.dataSource)
        isds.onCreate = { assertEquals(0, counting.open.get(), "a JDBC connection was held across CreateMessage") }
        val w = worker(isds, box(5), counting)
        assertEquals(1, w.drain(1))
        assertEquals(1, isds.created.size)
        val messageId = store.detail(reply.replyId, approver).isdsMessageId!!
        isds.delivery =
            pki.sign(TestPki.deliveryXml(messageId, 6, "2026-12-01T10:00:00+01:00", "2026-12-02T09:00:00+01:00"))
        assertEquals(1, w.archiveSent(5))
        assertEquals(0, w.archiveSent(5))
        assertEquals(1, w.trackDelivery(5))
        val tracked = store.detail(reply.replyId, approver)
        assertEquals("ACCEPTED", tracked.deliveryBasis)
        val kinds = db.dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT kind FROM legal_worm_object WHERE object_key LIKE ? OR object_key = ? ORDER BY kind",
            )
                .use {
                    it.setString(1, "replies/${reply.replyId}/%")
                    it.setString(2, "inbound/${reply.receiptId}/message.zfo")
                    it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
                }
        }
        assertEquals(listOf("INBOUND_MESSAGE", "REPLY_DELIVERY_INFO", "REPLY_REQUEST", "REPLY_SIGNED_MESSAGE"), kinds)
        assertEquals(
            1L,
            count(
                "SELECT count(*) FROM legal_reply_delivery_event WHERE signature_status = 'VERIFIED' AND reply_id = ?",
                reply.replyId,
            ),
        )
    }

    @Test
    fun `an unverified delivery receipt is kept but never moves the delivery state`() {
        val reply = approved(box(6))
        val isds = FakeIsds()
        val w = worker(isds, box(6))
        w.drain(1)
        val messageId = store.detail(reply.replyId, approver).isdsMessageId!!
        isds.delivery =
            pki.sign(
                TestPki.deliveryXml(messageId, 6, "2026-12-01T10:00:00+01:00", "2026-12-02T09:00:00+01:00"),
                trusted = false,
            )
        w.trackDelivery(5)
        assertEquals("PENDING", store.detail(reply.replyId, approver).deliveryBasis)
        assertEquals(
            1L,
            count(
                "SELECT count(*) FROM legal_reply_delivery_event WHERE signature_status = 'UNVERIFIED' AND reply_id = ?",
                reply.replyId,
            ),
        )
    }

    @Test
    fun `SLA gauges are measured from the database and read zero when nothing is overdue`() {
        val metrics = ReplyMetrics(null)
        assertNull(metrics.value(ReplyMetrics.OVERDUE), "a gauge existed before any measurement")
        ReplySla(db.dataSource).measure(metrics)
        val before = metrics.value(ReplyMetrics.OVERDUE)!!
        // Receipt delivered by fiction long ago, so a due date in the past is still >= its start.
        val old = receipt(deliveryStatus = 5, deliveredAt = "2026-01-05T10:00:00+01:00")
        val overdue = store.create(old, officer, input(dueDate = java.time.LocalDate.parse("2026-01-20")), null)
        ReplySla(db.dataSource).measure(metrics)
        assertEquals(before + 1, metrics.value(ReplyMetrics.OVERDUE))
        assertTrue(metrics.value(ReplyMetrics.OLDEST_OVERDUE_AGE)!! in 1.0..(Duration.ofDays(400).seconds.toDouble()))
        store.withdraw(overdue.replyId, officer, 0)
    }

    @Test
    fun `deadline at-risk gauge counts open replies due within two days, not later ones`() {
        val metrics = ReplyMetrics(null)
        assertNull(metrics.value(ReplyMetrics.AT_RISK), "a gauge existed before any measurement")
        ReplySla(db.dataSource).measure(metrics)
        val before = metrics.value(ReplyMetrics.AT_RISK)!!
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/Prague"))
        val soon = draft(dueDate = today.plusDays(1))
        val later = draft(dueDate = today.plusDays(10))
        ReplySla(db.dataSource).measure(metrics)
        assertEquals(before + 1, metrics.value(ReplyMetrics.AT_RISK), "only the reply due tomorrow is at risk")
        store.withdraw(soon.replyId, officer, 0)
        ReplySla(db.dataSource).measure(metrics)
        assertEquals(before, metrics.value(ReplyMetrics.AT_RISK), "a withdrawn reply is no longer at risk")
        store.withdraw(later.replyId, officer, 0)
    }

    // ----------------------------------------------------------------------------------------

    private inner class FakeIsds : IsdsOutbound {
        val created: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val idents = Collections.synchronizedMap(mutableMapOf<String, String>())
        var failAfterAccept = false
        var failBeforeAccept = false
        var onCreate: () -> Unit = {}
        var delivery: ByteArray? = null

        override fun createMessage(request: ByteArray): String {
            onCreate()
            Thread.sleep(50)
            if (failBeforeAccept) throw IsdsCallException(IsdsFailureKind.TRANSPORT, "connect refused")
            val id = nextId.incrementAndGet().toString()
            created += id
            idents[
                Regex(
                    "<v:dmSenderIdent>([^<]+)</v:dmSenderIdent>",
                ).find(request.decodeToString())!!.groupValues[1],
            ] =
                id
            if (failAfterAccept) throw IsdsCallException(IsdsFailureKind.TRANSPORT, "read timed out")
            return id
        }

        var truncatedScan = false
        var sentCopy: (String) -> ByteArray = { pki.sign(TestPki.envelope(it)) }

        /** Scans that throw a non-ISDS RuntimeException before answering (a bug, a race). */
        var scanBombs = 0

        override fun sentMessageBySenderIdent(from: Instant, to: Instant, senderIdent: String): String? {
            if (scanBombs > 0) {
                scanBombs--
                error("unexpected settlement failure")
            }
            if (truncatedScan) throw IsdsCallException(IsdsFailureKind.PROTOCOL, "scan truncated")
            return idents[senderIdent]
        }

        override fun signedSentMessage(messageId: String): ByteArray = sentCopy(messageId)

        override fun deliveryInfo(messageId: String): ByteArray = checkNotNull(delivery)
    }

    private fun worker(isds: IsdsOutbound, mailbox: String, source: DataSource = db.dataSource) = ReplySendWorker(
        PostgresReplyOutbox(source, "isds:$mailbox"),
        isds,
        settings.evidence,
        EvidenceBackend.POSTGRES,
        verifier,
        ReplyMetrics(null),
        10,
        "legal-reply-10y",
        fast,
    )

    private fun actor(subject: String, cleared: Boolean = false, sub: String? = "sub-$subject") = ReplyActor(
        InboxOperator(subject, MAILBOXES),
        supervisor = false,
        restrictedClearance = cleared,
        personSub = sub,
    )

    private fun input(
        basis: LegalBasis = LegalBasis.COURT_EXECUTOR,
        restricted: Boolean = false,
        fields: Set<DisclosureField> = setOf(DisclosureField.ACCOUNT_BALANCE),
        dueDate: java.time.LocalDate? = null,
    ) = ReplyDraftInput(
        basis,
        fields,
        restricted,
        "Sdělení k žádosti",
        "JUDr. Test",
        "REF-1",
        "OB-2026-1",
        listOf(ReplyRulesTest.pdfA("odpoved.pdf")),
        dueDate,
    )

    private fun draft(
        basis: LegalBasis = LegalBasis.COURT_EXECUTOR,
        restricted: Boolean = false,
        cleared: Boolean = false,
        fields: Set<DisclosureField> = setOf(DisclosureField.ACCOUNT_BALANCE),
        dueDate: java.time.LocalDate? = null,
        mailbox: String = box(0),
    ): ReplyView = store.create(
        receipt(mailbox = mailbox, restrictedTriage = basis.restricted),
        actor("officer-subject", cleared),
        input(basis, restricted, fields, dueDate),
        null,
    )

    private fun approved(mailbox: String): ReplyView {
        val reply = draft(mailbox = mailbox)
        return store.approve(reply.replyId, approver, 0, reply.contentSha256)
    }

    @Suppress("LongParameterList")
    private fun receipt(
        trusted: Boolean = true,
        mailbox: String = box(0),
        restrictedTriage: Boolean = false,
        classify: Boolean = true,
        deliveryStatus: Int = 4,
        deliveredAt: String = "2026-12-01T10:00:00+01:00",
    ): UUID {
        val id = nextId.incrementAndGet().toString()
        val source = pki.sign(TestPki.envelope(id), trusted = trusted)
        val delivery = pki.sign(TestPki.deliveryXml(id, deliveryStatus, deliveredAt, null))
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
            mailbox,
            downloads,
            PostgresLegalDeliveryInbox(db.dataSource),
            verifier,
        ).importMessage(id)
        val receiptId = (outcome as LegalDeliveryOutcome.Received).receiptId
        if (classify) {
            val bases = if (restrictedTriage) RESTRICTED_BASES else OPEN_BASES
            store.classify(receiptId, triage, restrictedTriage, bases, "synthetic triage")
        }
        return receiptId
    }

    private fun currentId(replyId: UUID): String =
        text("SELECT isds_message_id FROM legal_reply WHERE reply_id = ?", replyId)

    private fun makeDue(replyId: UUID) = db.dataSource.connection.use { c ->
        c.prepareStatement(
            "UPDATE legal_reply_outbox SET next_attempt_at = now() - interval '1 second' WHERE reply_id = ?",
        ).use {
            it.setObject(1, replyId)
            it.executeUpdate()
        }
    }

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

    private fun Connection.run(sql: String, id: UUID) = prepareStatement(sql).use {
        it.setObject(1, id)
        it.execute()
    }

    /** Rewrites a row to the shape it had before V19; the guards forbid that to every other writer. */
    private fun withoutGuards(table: String, sql: String, id: UUID) = db.dataSource.connection.use { c ->
        c.createStatement().use { it.execute("ALTER TABLE $table DISABLE TRIGGER USER") }
        c.prepareStatement(sql).use {
            it.setObject(1, id)
            assertEquals(1, it.executeUpdate())
        }
        c.createStatement().use { it.execute("ALTER TABLE $table ENABLE TRIGGER USER") }
    }

    private fun count(sql: String, vararg p: Any): Long = db.scalar<Long>(sql, *p)!!

    private fun text(sql: String, vararg p: Any): String = db.scalar<String>(sql, *p)!!

    private fun rows(sql: String, id: UUID): List<String> = db.dataSource.connection.use { c ->
        c.prepareStatement(sql).use {
            it.setObject(1, id)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }

    private fun audit(id: UUID) = rows("SELECT action FROM legal_reply_audit WHERE reply_id = ? ORDER BY id", id)

    private fun attempts(id: UUID) =
        rows("SELECT event FROM legal_reply_send_attempt WHERE reply_id = ? ORDER BY id", id)

    private val triage = actor("intake-subject", cleared = true)

    private companion object {
        val RESTRICTED_BASES = setOf(LegalBasis.CRIMINAL_PROCEEDINGS, LegalBasis.FINANCIAL_INTELLIGENCE_UNIT)
        val OPEN_BASES = LegalBasis.entries.filterNot { it.restricted }.toSet()

        const val LOCK_WAITERS = "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"

        fun box(n: Int) = "test-bank-$n"
        val MAILBOXES = (0..19).map { "isds:${box(it)}" }
    }
}

/** Counts connections currently borrowed and not yet closed. */
private class ReplyCountingDataSource(private val delegate: DataSource) : DataSource by delegate {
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
