// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import java.util.UUID

internal class LegalCaseMissing : RuntimeException()
internal class LegalCaseConflict : RuntimeException()

internal interface LegalCaseStore {
    fun create(actor: LegalCaseActor, command: CreateLegalCase): LegalCaseView

    fun list(actor: LegalCaseActor, offset: Int): LegalCasePage

    fun detail(caseId: UUID, actor: LegalCaseActor): LegalCaseView

    fun assign(caseId: UUID, actor: LegalCaseActor, expectedRevision: Int, assignee: String): LegalCaseView

    fun reviseInstrument(
        caseId: UUID,
        instrumentId: UUID,
        actor: LegalCaseActor,
        expectedRevision: Int,
        snapshot: LegalInstrumentSnapshot,
    ): LegalInstrumentRevisionView

    fun timeline(caseId: UUID, actor: LegalCaseActor): LegalCaseTimeline
}
