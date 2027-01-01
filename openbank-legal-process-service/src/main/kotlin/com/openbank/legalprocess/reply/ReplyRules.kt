// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("TooManyFunctions")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.StaffPerson
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat

/**
 * Categories of banking-secrecy data a reply may disclose. A draft declares every category its
 * attachments contain; the declared set must lie inside what the request's legal basis allows.
 */
enum class DisclosureField {
    /** "No account / no records" — the negative answer, always permitted. */
    NO_RECORDS,
    ACCOUNT_EXISTENCE,
    ACCOUNT_HOLDER_IDENTIFICATION,
    ACCOUNT_BALANCE,
    TRANSACTION_HISTORY,
    AUTHORISED_PERSONS,
    SAFE_DEPOSIT_BOX,
}

/**
 * The statutory basis on which an authority asked (banking secrecy exceptions, Act 21/1992
 * s.38(3), and the procedural acts behind each authority). [restricted] bases carry a
 * no-notice / tipping-off duty (criminal procedure s.8, AML Act s.38): their replies are
 * visible only to holders of [LEGAL_RESTRICTED].
 *
 * The field allow-lists are a conservative ENGINEERING default, not legal advice. Every entry
 * is marked unverified in the CZ jurisdiction pack (`disclosure-scope`) until counsel signs it
 * off; narrowing one is always safe, widening one needs counsel review.
 */
enum class LegalBasis(val allowed: Set<DisclosureField>, val restricted: Boolean) {
    COURT_CIVIL_PROCEEDINGS(BASE + DisclosureField.AUTHORISED_PERSONS, restricted = false),
    COURT_EXECUTOR(BASE, restricted = false),
    INSOLVENCY_ADMINISTRATOR(BASE, restricted = false),
    TAX_ADMINISTRATION(BASE + DisclosureField.AUTHORISED_PERSONS, restricted = false),
    CUSTOMS_ADMINISTRATION(BASE, restricted = false),
    CRIMINAL_PROCEEDINGS(DisclosureField.entries.toSet(), restricted = true),
    FINANCIAL_INTELLIGENCE_UNIT(DisclosureField.entries.toSet(), restricted = true),
}

private val BASE: Set<DisclosureField>
    get() = setOf(
        DisclosureField.NO_RECORDS,
        DisclosureField.ACCOUNT_EXISTENCE,
        DisclosureField.ACCOUNT_HOLDER_IDENTIFICATION,
        DisclosureField.ACCOUNT_BALANCE,
        DisclosureField.TRANSACTION_HISTORY,
    )

enum class RecipientSource { INBOUND_SENDER, SUPERVISOR_OVERRIDE }

/**
 * SEND_FAILED: the outbox gave up and a final ISDS reconciliation found no accepted copy. Its own
 * value, never shared with SENT; a supervisor may requeue it (back to APPROVED) or a new reply
 * may be drafted (#18747).
 */
enum class ReplyStatus { DRAFT, APPROVED, SENT, WITHDRAWN, SEND_FAILED }

/** Why a reply was refused. Closed set: carried to the API as a code, never with content. */
enum class ReplyRefusal {
    SCOPE_EXCEEDED,
    RESTRICTED_BASIS_NOT_RESTRICTED,
    RECIPIENT_UNPINNED,
    RECIPIENT_INVALID,
    OVERRIDE_REASON_MISSING,
    ATTACHMENT_INVALID,
    ATTACHMENTS_TOO_LARGE,
    FIELD_INVALID,
    MAKER_IS_CHECKER,
    MACHINE_PRINCIPAL,
    NOT_A_DRAFT,
    VERSION_CONFLICT,
    CONTENT_CHANGED,
    RESTRICTED_CLEARANCE,
    NOT_MAKER,
    UNCLASSIFIED,
    BASIS_NOT_ALLOWED,
    RECLASSIFIED,
    CLASSIFIER_IS_MAKER,
    CLASSIFIER_IS_CHECKER,
    DUE_DATE_INVALID,
    CLASSIFICATION_INVALID,
    NOT_SEND_FAILED,
    REQUEUE_REASON_MISSING,

    /** A court-notification obligation already has a live (draft, approved or sent) notice. */
    OBLIGATION_ALREADY_DRAFTED,
}

/**
 * Triage of an inbound request by intake or counsel: whether it is tipping-off restricted and
 * which bases a reply may cite. The maker of a reply never chooses these.
 */
data class ReceiptClassification(val restricted: Boolean, val allowedBases: Set<LegalBasis>, val classifiedBy: String)

class ReplyRefused(val refusal: ReplyRefusal) : RuntimeException(refusal.name)

/** One document attached to an outbound reply. */
class ReplyAttachment(val fileName: String, val mimeType: String, val content: ByteArray) {
    val sha256: String = sha256Hex(content)

    override fun toString(): String = "ReplyAttachment($mimeType, ${content.size} bytes)"
}

/** What the officer asks to send, before any database state is consulted. */
@Suppress("LongParameterList")
class ReplyDraftInput(
    val legalBasis: LegalBasis,
    val disclosedFields: Set<DisclosureField>,
    val restricted: Boolean,
    val annotation: String,
    val toHands: String?,
    val recipientRefNumber: String?,
    val senderRefNumber: String?,
    val attachments: List<ReplyAttachment>,
    val dueDate: LocalDate?,
)

/**
 * Pure reply rules: disclosure scope, tipping-off class, recipient pinning, attachment shape,
 * maker-checker. No framework imports; every refusal is unit-testable.
 */
object ReplyRules {
    /** ISDS data-box id: seven characters of [a-z0-9]. */
    val DATABOX_ID = Regex("[a-z0-9]{7}")
    const val ANNOTATION_LIMIT = 255
    const val SHORT_FIELD_LIMIT = 50
    const val OVERRIDE_REASON_LIMIT = 500
    const val MAX_ATTACHMENTS = 20

    /** Total decoded attachment bytes. ISDS accepts more; the HTTP body cap is the binding limit. */
    const val MAX_TOTAL_BYTES = 10 * 1024 * 1024
    private val FILE_NAME = Regex("[\\p{L}\\p{N} ._()-]{1,120}\\.(pdf|zfo)")
    private val PDF_MAGIC = "%PDF-".toByteArray()
    private val PDFA_MARKER = "pdfaid:part".toByteArray()

    /** Mime types allowed in a reply: PDF/A documents and ZFO (signed ISDS message) originals. */
    val MIME_TYPES = mapOf("pdf" to "application/pdf", "zfo" to "application/vnd.software602.filler.form-xml-zip")

    fun validateDraft(input: ReplyDraftInput) {
        scope(input.legalBasis, input.disclosedFields, input.restricted)
        text(input.annotation, ANNOTATION_LIMIT, required = true)
        input.toHands?.let { text(it, SHORT_FIELD_LIMIT) }
        input.recipientRefNumber?.let { text(it, SHORT_FIELD_LIMIT) }
        input.senderRefNumber?.let { text(it, SHORT_FIELD_LIMIT) }
        attachments(input.attachments)
    }

    /**
     * Need-to-know: every declared field must be allowed by the basis, at least one field is
     * declared, and a tipping-off basis can never produce an unrestricted reply.
     */
    fun scope(basis: LegalBasis, fields: Set<DisclosureField>, restricted: Boolean) {
        if (fields.isEmpty() || !basis.allowed.containsAll(fields)) refuse(ReplyRefusal.SCOPE_EXCEEDED)
        if (basis.restricted && !restricted) refuse(ReplyRefusal.RESTRICTED_BASIS_NOT_RESTRICTED)
    }

    /** A classification naming a criminal or FIU basis must itself be restricted. */
    fun classification(restricted: Boolean, bases: Set<LegalBasis>, reason: String) {
        val valid = bases.isNotEmpty() &&
            (restricted || bases.none { it.restricted }) &&
            reason.isNotBlank() &&
            reason.length <= OVERRIDE_REASON_LIMIT
        if (!valid) refuse(ReplyRefusal.CLASSIFICATION_INVALID)
    }

    /**
     * Applies the receipt's triage to a draft: no triage ⇒ no draft (fail closed); the basis must
     * be one triage allowed; nobody who ever triaged the receipt can be the maker; restricted is inherited and a
     * draft can only raise it. [classifiers] is newest first; see [triagedByIdentifiedPerson].
     * Returns the effective restricted flag.
     */
    fun classified(
        classification: ReceiptClassification?,
        basis: LegalBasis,
        requested: Boolean,
        maker: StaffPerson,
        classifiers: List<StaffPerson>,
    ): Boolean {
        val triage = classification ?: refuse(ReplyRefusal.UNCLASSIFIED)
        if (!maker.identified) refuse(ReplyRefusal.MACHINE_PRINCIPAL)
        triagedByIdentifiedPerson(classifiers)
        if (classifiers.any(maker::matches)) refuse(ReplyRefusal.CLASSIFIER_IS_MAKER)
        if (basis !in triage.allowedBases) refuse(ReplyRefusal.BASIS_NOT_ALLOWED)
        return triage.restricted || requested
    }

    /** The deadline lies between the start date and [maxDays] after it. */
    fun dueDate(due: java.time.LocalDate, start: java.time.LocalDate, maxDays: Int) {
        if (due.isBefore(start) || due.isAfter(start.plusDays(maxDays.toLong()))) refuse(ReplyRefusal.DUE_DATE_INVALID)
    }

    /**
     * The recipient is the verified sender of the inbound request. Only a supervisor may name
     * another box, and only with a reason; the override is recorded and audited.
     */
    fun recipient(
        pinned: String?,
        override: String?,
        overrideReason: String?,
        supervisor: Boolean,
    ): Pair<String, RecipientSource> {
        if (override == null) {
            val box = pinned ?: refuse(ReplyRefusal.RECIPIENT_UNPINNED)
            if (!DATABOX_ID.matches(box)) refuse(ReplyRefusal.RECIPIENT_INVALID)
            return box to RecipientSource.INBOUND_SENDER
        }
        if (!supervisor) refuse(ReplyRefusal.RECIPIENT_UNPINNED)
        if (!DATABOX_ID.matches(override)) refuse(ReplyRefusal.RECIPIENT_INVALID)
        val reason = overrideReason?.trim().orEmpty()
        if (reason.isEmpty() || reason.length > OVERRIDE_REASON_LIMIT) refuse(ReplyRefusal.OVERRIDE_REASON_MISSING)
        return override to RecipientSource.SUPERVISOR_OVERRIDE
    }

    /**
     * Maker ≠ checker by username and by token `sub`, and no machine identity approves anything. A
     * draft whose maker's `sub` was never recorded cannot be approved: withdraw it and draft again.
     */
    fun approver(maker: StaffPerson, approver: StaffPerson, machine: Boolean) {
        if (machine || !approver.identified) refuse(ReplyRefusal.MACHINE_PRINCIPAL)
        if (!maker.identified || maker.matches(approver)) refuse(ReplyRefusal.MAKER_IS_CHECKER)
    }

    /**
     * The newest triage (first in [classifiers]) must name its person by token `sub`. One recorded
     * before the `sub` was stored counts as no triage until an identified person triages again.
     */
    fun triagedByIdentifiedPerson(classifiers: List<StaffPerson>) {
        if (classifiers.firstOrNull()?.identified != true) refuse(ReplyRefusal.UNCLASSIFIED)
    }

    /** Keycloak names service accounts `service-account-<clientId>`; any such subject is a machine. */
    fun isMachineSubject(subject: String): Boolean = subject.startsWith("service-account-")

    fun attachments(files: List<ReplyAttachment>) {
        if (files.isEmpty() || files.size > MAX_ATTACHMENTS) refuse(ReplyRefusal.ATTACHMENT_INVALID)
        if (files.sumOf { it.content.size.toLong() } > MAX_TOTAL_BYTES) refuse(ReplyRefusal.ATTACHMENTS_TOO_LARGE)
        files.forEach { file ->
            val match = FILE_NAME.matchEntire(file.fileName) ?: refuse(ReplyRefusal.ATTACHMENT_INVALID)
            val extension = match.groupValues[1]
            if (MIME_TYPES[extension] != file.mimeType) refuse(ReplyRefusal.ATTACHMENT_INVALID)
            when (extension) {
                "pdf" -> if (!isPdfA(file.content)) refuse(ReplyRefusal.ATTACHMENT_INVALID)
                "zfo" -> if (file.content.isEmpty()) refuse(ReplyRefusal.ATTACHMENT_INVALID)
            }
        }
    }

    /**
     * Shape check only: a PDF header plus a PDF/A identification entry in its XMP metadata. Full
     * PDF/A conformance (veraPDF) is a follow-up; this refuses an ordinary PDF or a renamed file.
     */
    fun isPdfA(bytes: ByteArray): Boolean = bytes.size > PDF_MAGIC.size &&
        bytes.copyOfRange(0, PDF_MAGIC.size).contentEquals(PDF_MAGIC) &&
        indexOf(bytes, PDFA_MARKER) >= 0

    /**
     * Canonical digest of everything that goes on the wire. The approver approves THIS value, so
     * a draft changed between review and approval cannot be approved under the old review.
     */
    @Suppress("LongParameterList")
    fun contentDigest(
        recipient: String,
        basis: LegalBasis,
        fields: Set<DisclosureField>,
        annotation: String,
        toHands: String?,
        recipientRefNumber: String?,
        senderRefNumber: String?,
        dueDate: LocalDate,
        attachmentDigests: List<Pair<String, String>>,
    ): String {
        val canonical = buildString {
            append("v2\n").append(dueDate).append('\n').append(recipient).append('\n').append(basis.name).append('\n')
            append(fields.map { it.name }.sorted().joinToString(",")).append('\n')
            listOf(annotation, toHands, recipientRefNumber, senderRefNumber).forEach {
                append(it?.length ?: -1).append(':').append(it.orEmpty()).append('\n')
            }
            attachmentDigests.forEach { (name, digest) ->
                append(name.length).append(':').append(name).append('=').append(digest).append('\n')
            }
        }
        return sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    private fun text(value: String, limit: Int, required: Boolean = false) {
        val blank = required && value.isBlank()
        val malformed = value.length > limit || value.any { it.isISOControl() }
        if (blank || malformed) refuse(ReplyRefusal.FIELD_INVALID)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun refuse(refusal: ReplyRefusal): Nothing = throw ReplyRefused(refusal)
}

fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/**
 * Clearance for tipping-off-restricted replies (legal-orders operating model, PR #17943, D5 `legal:restricted`). No realm role
 * carries it yet, so today nobody can open a restricted reply: fail closed.
 */
const val LEGAL_RESTRICTED = "legal:restricted"
