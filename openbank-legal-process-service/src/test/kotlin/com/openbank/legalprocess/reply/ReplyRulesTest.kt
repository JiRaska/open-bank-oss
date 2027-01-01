// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.StaffPerson
import com.openbank.legalprocess.isds.IsdsAuthMode
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import com.openbank.legalprocess.worm.EvidenceBackend
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.time.LocalDate
import java.time.Period
import java.util.Optional

class ReplyRulesTest {
    private fun refusal(block: () -> Unit) = assertThrows<ReplyRefused>(block).refusal

    @Test
    fun `scope admits only fields the legal basis allows`() {
        ReplyRules.scope(LegalBasis.COURT_EXECUTOR, setOf(DisclosureField.ACCOUNT_BALANCE), restricted = false)
        // Negative: an executor is not entitled to the safe-deposit box register.
        assertEquals(
            ReplyRefusal.SCOPE_EXCEEDED,
            refusal { ReplyRules.scope(LegalBasis.COURT_EXECUTOR, setOf(DisclosureField.SAFE_DEPOSIT_BOX), false) },
        )
        assertEquals(
            ReplyRefusal.SCOPE_EXCEEDED,
            refusal {
                ReplyRules.scope(LegalBasis.COURT_EXECUTOR, emptySet(), false)
            },
        )
    }

    @Test
    fun `a tipping-off basis can never produce an unrestricted reply`() {
        ReplyRules.scope(LegalBasis.CRIMINAL_PROCEEDINGS, setOf(DisclosureField.TRANSACTION_HISTORY), restricted = true)
        assertEquals(
            ReplyRefusal.RESTRICTED_BASIS_NOT_RESTRICTED,
            refusal {
                ReplyRules.scope(LegalBasis.FINANCIAL_INTELLIGENCE_UNIT, setOf(DisclosureField.NO_RECORDS), false)
            },
        )
    }

    @Test
    fun `recipient is pinned to the verified sender and only a supervisor overrides it with a reason`() {
        assertEquals("abc1234" to RecipientSource.INBOUND_SENDER, ReplyRules.recipient("abc1234", null, null, false))
        assertEquals(ReplyRefusal.RECIPIENT_UNPINNED, refusal { ReplyRules.recipient(null, null, null, true) })
        // Negative: an officer cannot type a box id.
        assertEquals(
            ReplyRefusal.RECIPIENT_UNPINNED,
            refusal {
                ReplyRules.recipient("abc1234", "zzz9999", "x", false)
            },
        )
        assertEquals(ReplyRefusal.OVERRIDE_REASON_MISSING, refusal { ReplyRules.recipient(null, "zzz9999", " ", true) })
        assertEquals(ReplyRefusal.RECIPIENT_INVALID, refusal { ReplyRules.recipient(null, "ZZZ-999", "why", true) })
        assertEquals(
            "zzz9999" to RecipientSource.SUPERVISOR_OVERRIDE,
            ReplyRules.recipient(null, "zzz9999", "sender box unverified, confirmed by phone", true),
        )
    }

    @Test
    fun `maker cannot approve and no machine principal approves`() {
        val officer = StaffPerson("officer", "sub-officer")
        val approver = StaffPerson("approver", "sub-approver")
        ReplyRules.approver(officer, approver, machine = false)
        fun refused(expected: ReplyRefusal, maker: StaffPerson, checker: StaffPerson, machine: Boolean = false) =
            assertEquals(expected, refusal { ReplyRules.approver(maker, checker, machine) }, "$maker / $checker")
        refused(ReplyRefusal.MAKER_IS_CHECKER, officer, officer)
        // Either identifier is enough: a changed username, and a username that passed to someone else.
        refused(ReplyRefusal.MAKER_IS_CHECKER, officer, StaffPerson("officer-renamed", "sub-officer"))
        refused(ReplyRefusal.MAKER_IS_CHECKER, officer, StaffPerson("officer", "sub-somebody-else"))
        // A step without a sub never completes a two-person decision, whatever the usernames are.
        refused(ReplyRefusal.MAKER_IS_CHECKER, StaffPerson("officer", null), approver)
        listOf(null, "", " ").forEach {
            refused(ReplyRefusal.MACHINE_PRINCIPAL, officer, StaffPerson("approver", it))
        }
        refused(ReplyRefusal.MACHINE_PRINCIPAL, officer, approver, machine = true)
        assertTrue(ReplyRules.isMachineSubject("service-account-openbank-services"))
        assertFalse(ReplyRules.isMachineSubject("approver-subject"))
    }

    @Test
    fun `attachments must be PDF-A or ZFO and within size`() {
        ReplyRules.attachments(listOf(pdfA("odpoved.pdf")))
        val plainPdf = ReplyAttachment("odpoved.pdf", "application/pdf", "%PDF-1.7 plain".toByteArray())
        assertEquals(ReplyRefusal.ATTACHMENT_INVALID, refusal { ReplyRules.attachments(listOf(plainPdf)) })
        val renamed = ReplyAttachment("odpoved.exe.pdf", "application/pdf", "MZ".toByteArray())
        assertEquals(ReplyRefusal.ATTACHMENT_INVALID, refusal { ReplyRules.attachments(listOf(renamed)) })
        val wrongMime = ReplyAttachment("a.pdf", "text/html", pdfA("a.pdf").content)
        assertEquals(ReplyRefusal.ATTACHMENT_INVALID, refusal { ReplyRules.attachments(listOf(wrongMime)) })
        assertEquals(ReplyRefusal.ATTACHMENT_INVALID, refusal { ReplyRules.attachments(emptyList()) })
        val huge = ReplyAttachment(
            "a.pdf",
            "application/pdf",
            pdfA("a.pdf").content + ByteArray(ReplyRules.MAX_TOTAL_BYTES),
        )
        assertEquals(ReplyRefusal.ATTACHMENTS_TOO_LARGE, refusal { ReplyRules.attachments(listOf(huge)) })
    }

    @Test
    fun `content digest changes with every field that goes on the wire`() {
        val base = digest()
        assertEquals(base, digest())
        assertNotEquals(base, digest(recipient = "zzz9999"))
        assertNotEquals(base, digest(annotation = "Other"))
        assertNotEquals(
            base,
            digest(fields = setOf(DisclosureField.ACCOUNT_BALANCE, DisclosureField.TRANSACTION_HISTORY)),
        )
        assertNotEquals(base, digest(attachment = "f".repeat(64)))
        assertNotEquals(base, digest(due = LocalDate.parse("2026-12-21")))
        // Field boundaries are length-prefixed: moving text between fields changes the digest.
        assertNotEquals(digest(annotation = "ab", toHands = null), digest(annotation = "a", toHands = "b"))
    }

    @Test
    fun `due date prefers the request, then the pack, then the default`() {
        val start = LocalDate.parse("2026-12-01")
        val packed = ReplyDueDates(Period.ofDays(8), 15)
        assertEquals(
            ReplyDueDate(LocalDate.parse("2026-12-05"), DueDateSource.REQUEST),
            packed.due(LocalDate.parse("2026-12-05"), start),
        )
        assertEquals(
            ReplyDueDate(LocalDate.parse("2026-12-09"), DueDateSource.JURISDICTION_PACK),
            packed.due(null, start),
        )
        assertEquals(
            ReplyDueDate(LocalDate.parse("2026-12-16"), DueDateSource.CONFIGURED_DEFAULT),
            ReplyDueDates(null, 15).due(null, start),
        )
        assertThrows<IllegalArgumentException> { ReplyDueDates(null, 0) }
    }

    @Test
    fun `jurisdiction pack deadline is read when set, absent when null, refused when malformed`() {
        fun pack(deadline: String) = Files.createTempFile("cz-pack", ".json").also {
            Files.writeString(it, """{"jurisdiction":"CZ","rules":[{"id":"disclosure-scope","deadline":$deadline}]}""")
        }
        assertEquals(null, ReplyDueDates.packDeadline(pack("null")))
        assertEquals(Period.ofDays(15), ReplyDueDates.packDeadline(pack("\"P15D\"")))
        assertThrows<IllegalStateException> { ReplyDueDates.packDeadline(pack("\"fifteen\"")) }
        val sk = Files.createTempFile("sk-pack", ".json").also {
            Files.writeString(it, """{"jurisdiction":"SK","rules":[]}""")
        }
        assertThrows<IllegalStateException> { ReplyDueDates.packDeadline(sk) }
    }

    @Test
    fun `production sending requires certificate auth and storage-enforced WORM`() {
        fun validate(
            env: IsdsSoapDownloads.Environment,
            mailbox: String,
            auth: IsdsAuthMode,
            backend: EvidenceBackend,
        ) = ReplySendPolicy.validate(true, env, productionEnabled = true, auth, Optional.of(mailbox), backend, 10)
        val prod = IsdsSoapDownloads.Environment.PRODUCTION
        validate(prod, "bank-box", IsdsAuthMode.CERTIFICATE, EvidenceBackend.S3_OBJECT_LOCK)
        assertThrows<IllegalArgumentException> {
            validate(prod, "bank-box", IsdsAuthMode.CERTIFICATE, EvidenceBackend.POSTGRES)
        }
        assertThrows<IllegalArgumentException> {
            validate(prod, "bank-box", IsdsAuthMode.BASIC, EvidenceBackend.S3_OBJECT_LOCK)
        }
        assertThrows<IllegalArgumentException> {
            validate(prod, "test-box", IsdsAuthMode.CERTIFICATE, EvidenceBackend.S3_OBJECT_LOCK)
        }
        assertThrows<IllegalArgumentException> {
            validate(
                IsdsSoapDownloads.Environment.PUBLIC_TEST,
                "bank-box",
                IsdsAuthMode.BASIC,
                EvidenceBackend.POSTGRES,
            )
        }
        assertThrows<IllegalStateException> {
            ReplySendPolicy.validate(
                true,
                prod,
                true,
                IsdsAuthMode.CERTIFICATE,
                Optional.empty(),
                EvidenceBackend.S3_OBJECT_LOCK,
                10,
            )
        }
        assertFalse(
            ReplySendPolicy.validate(
                false,
                prod,
                false,
                IsdsAuthMode.BASIC,
                Optional.empty(),
                EvidenceBackend.POSTGRES,
                10,
            )
                .sendEnabled,
        )
    }

    private fun digest(
        recipient: String = "abc1234",
        annotation: String = "Sdělení",
        toHands: String? = null,
        fields: Set<DisclosureField> = setOf(DisclosureField.ACCOUNT_BALANCE),
        attachment: String = "a".repeat(64),
        due: LocalDate = LocalDate.parse("2026-12-20"),
    ) = ReplyRules.contentDigest(
        recipient,
        LegalBasis.COURT_EXECUTOR,
        fields,
        annotation,
        toHands,
        null,
        null,
        due,
        listOf("odpoved.pdf" to attachment),
    )

    companion object {
        fun pdfA(name: String) = ReplyAttachment(
            name,
            "application/pdf",
            "%PDF-1.7\n<x:xmpmeta><rdf:Description pdfaid:part=\"2\" pdfaid:conformance=\"B\"/></x:xmpmeta>\n%%EOF"
                .toByteArray(),
        )
    }
}
