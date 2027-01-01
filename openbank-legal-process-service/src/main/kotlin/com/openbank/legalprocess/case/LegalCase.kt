// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.fasterxml.jackson.annotation.JsonIgnore
import com.openbank.legalprocess.StaffPerson
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

internal enum class LegalInstrumentKind {
    ENFORCEMENT,
    INFO_REQUEST,
    INSOLVENCY,
    ;

    companion object {
        fun parse(value: String?): LegalInstrumentKind = entries.firstOrNull { it.name == value }
            ?: throw IllegalArgumentException("Unsupported legal instrument kind")
    }
}

internal enum class VerificationStatus { REVIEW_REQUIRED }

internal enum class LegalCaseOperation { CREATE, LIST, READ_DETAIL, ASSIGN, REVISE_INSTRUMENT, READ_TIMELINE }

internal enum class LegalCaseAuditAction {
    CREATE,
    LIST,
    READ_DETAIL,
    ASSIGN,
    REVISE_INSTRUMENT,
    READ_TIMELINE,
    PROPOSE_RESTRICTION,
    CONFIRM_RESTRICTION,
    READ_RESTRICTIONS,
}

/** A complete, unverified extraction. No field in this model asserts a legal effect or application time. */
@Suppress("LongParameterList")
internal data class LegalInstrumentSnapshot(
    val kind: LegalInstrumentKind,
    val jurisdiction: String,
    val subjectPartyId: UUID,
    val issuedAt: Instant,
    val servedAt: Instant?,
    val publishedAt: Instant?,
    val triggerAt: Instant,
    val knownAt: Instant,
    val authorityReference: String,
    val evidenceReference: String,
    val evidenceDigest: String,
    val packRevision: String,
    val reviewData: Map<String, String>,
) {
    @get:JsonIgnore
    val verificationStatus: VerificationStatus get() = VerificationStatus.REVIEW_REQUIRED

    fun validated(): LegalInstrumentSnapshot = apply {
        require(JURISDICTION.matches(jurisdiction)) { "Invalid jurisdiction" }
        require(authorityReference.isNotBlank() && authorityReference.length <= MAX_REFERENCE) {
            "Invalid authority reference"
        }
        require(evidenceReference.isNotBlank() && evidenceReference.length <= MAX_EVIDENCE_REFERENCE) {
            "Invalid evidence reference"
        }
        require(SHA256.matches(evidenceDigest)) { "Invalid evidence digest" }
        require(packRevision.isNotBlank() && packRevision.length <= MAX_PACK_REVISION) { "Invalid pack revision" }
        require(reviewData.isNotEmpty() && reviewData.all { (key, value) -> key.isNotBlank() && value.isNotBlank() }) {
            "Review data is incomplete"
        }
        when (kind) {
            LegalInstrumentKind.ENFORCEMENT, LegalInstrumentKind.INFO_REQUEST -> {
                require(servedAt != null && publishedAt == null) { "This instrument uses servedAt only" }
            }

            LegalInstrumentKind.INSOLVENCY -> require(publishedAt != null && servedAt == null) {
                "Insolvency uses publishedAt only"
            }
        }
        require(!triggerAt.isBefore(issuedAt)) { "Trigger precedes issue" }
        require(!knownAt.isBefore(triggerAt)) { "Knowledge precedes its trigger" }
    }

    /** SHA-256 over a length-prefixed canonical snapshot, including sorted review-data entries. */
    fun digest(): String = canonicalDigest(
        buildList {
            add(kind.name)
            add(jurisdiction)
            add(subjectPartyId.toString())
            add(issuedAt.toString())
            add(servedAt?.toString())
            add(publishedAt?.toString())
            add(triggerAt.toString())
            add(knownAt.toString())
            add(authorityReference)
            add(evidenceReference)
            add(evidenceDigest)
            add(packRevision)
            reviewData.toSortedMap().forEach { (key, value) ->
                add(key)
                add(value)
            }
        },
    )

    private companion object {
        const val MAX_REFERENCE = 200
        const val MAX_EVIDENCE_REFERENCE = 512
        const val MAX_PACK_REVISION = 128
        val JURISDICTION = Regex("[A-Z]{2}")
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}

internal data class CreateLegalCase(
    val reference: String,
    val restricted: Boolean,
    val instrument: LegalInstrumentSnapshot,
)

internal data class LegalCaseActor(
    val subject: String,
    val restrictedClearance: Boolean,
    val mailboxNamespaces: List<String> = emptyList(),
    val restrictedCaseId: UUID? = null,
    /** The verified token `sub`; required to propose or confirm a restriction. */
    val personSub: String? = null,
) {
    val person: StaffPerson get() = StaffPerson(subject, personSub)
}

internal data class LegalVerificationReview(
    val status: VerificationStatus,
    val caseId: UUID,
    val instrumentId: UUID,
    val revision: Int,
    val subjectPartyId: UUID,
    val evidenceDigest: String,
    val packRevision: String,
)

internal data class LegalInstrumentRevisionView(
    val caseId: UUID,
    val instrumentId: UUID,
    val revision: Int,
    val snapshot: LegalInstrumentSnapshot,
    val digest: String,
    val verification: LegalVerificationReview,
    val actorSubject: String,
    val recordedAt: Instant,
)

internal data class LegalCaseView(
    val caseId: UUID,
    val reference: String,
    val restricted: Boolean,
    val revision: Int,
    val assignee: String?,
    val createdAt: Instant,
    val instruments: List<LegalInstrumentRevisionView>,
)

internal data class LegalCasePage(val items: List<LegalCaseView>, val hasMore: Boolean)

internal data class LegalCaseRevisionView(
    val caseId: UUID,
    val revision: Int,
    val reference: String,
    val restricted: Boolean,
    val assignee: String?,
    val digest: String,
    val actorSubject: String,
    val recordedAt: Instant,
)

internal data class LegalCaseAuditView(
    val id: Long,
    val caseId: UUID?,
    val actorSubject: String,
    val action: LegalCaseAuditAction,
    val objectRevision: Int?,
    val resultCount: Int,
    val recordedAt: Instant,
)

internal data class LegalCaseTimeline(
    val case: LegalCaseView,
    val caseRevisions: List<LegalCaseRevisionView>,
    val instrumentRevisions: List<LegalInstrumentRevisionView>,
    val audit: List<LegalCaseAuditView>,
)

internal fun assignmentDigest(caseId: UUID, revision: Int, assignee: String): String =
    canonicalDigest(listOf(caseId.toString(), revision.toString(), assignee))

internal fun creationDigest(caseId: UUID, reference: String, restricted: Boolean): String =
    canonicalDigest(listOf(caseId.toString(), reference, restricted.toString()))

private fun canonicalDigest(fields: List<String?>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fields.forEach { field ->
        val bytes = field?.toByteArray(StandardCharsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes?.size ?: -1).array())
        if (bytes != null) digest.update(bytes)
    }
    return HexFormat.of().formatHex(digest.digest())
}
