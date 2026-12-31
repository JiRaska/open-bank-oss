// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.case.CreateLegalCase
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalCaseView
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.legalprocess.case.LegalInstrumentSnapshot
import com.openbank.legalprocess.case.PostgresLegalCaseStore
import com.openbank.legalprocess.case.caseReceiptEvidenceReference
import com.openbank.legalprocess.worm.PostgresEvidenceStore
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Real case writes, including the mailbox and signed evidence checks, in the caller's migrated DB. */
internal class ReceiptCaseFixture(source: DataSource, mailboxes: List<String>) {
    private val cases = PostgresLegalCaseStore(source, PostgresEvidenceStore(source))
    private val actor = LegalCaseActor("case-maker", restrictedClearance = true, mailboxNamespaces = mailboxes)

    fun create(receiptId: UUID): LegalCaseView = cases.create(
        actor,
        CreateLegalCase("CASE-${UUID.randomUUID()}", restricted = true, instrument = snapshot(receiptId)),
    )

    fun replaceEvidence(case: LegalCaseView, receiptId: UUID) {
        val instrument = case.instruments.single()
        val replacement = instrument.snapshot.copy(
            evidenceReference = caseReceiptEvidenceReference(receiptId),
            evidenceDigest = "",
        )
        cases.reviseInstrument(case.caseId, instrument.instrumentId, actor, instrument.revision, replacement)
    }

    private fun snapshot(receiptId: UUID) = LegalInstrumentSnapshot(
        kind = LegalInstrumentKind.ENFORCEMENT,
        jurisdiction = "CZ",
        subjectPartyId = UUID.randomUUID(),
        issuedAt = Instant.parse("2026-12-01T08:00:00Z"),
        servedAt = Instant.parse("2026-12-02T09:00:00Z"),
        publishedAt = null,
        triggerAt = Instant.parse("2026-12-02T09:00:00Z"),
        knownAt = Instant.parse("2026-12-03T10:00:00Z"),
        authorityReference = "EX-2026-1",
        evidenceReference = caseReceiptEvidenceReference(receiptId),
        evidenceDigest = "",
        packRevision = "cz-2026.1",
        reviewData = mapOf("authorityReference" to "EX-2026-1", "requestedScope" to "ACCOUNT_BALANCE"),
    )
}
