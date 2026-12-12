// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Pins the evidence-chain hash to literals computed on `main` before the Quarkus 4 / Jackson 3
 * port. A stored evidence row is only verifiable while [EvidenceChain.recordHash] reproduces the
 * bytes it was stamped with, so any change to the canonical input (field order, separator,
 * timestamp rendering, charset) must fail here, not in a production `verify` call.
 *
 * The fixture uses a non-UTC offset with nanoseconds (the timestamp must be rendered as a
 * microsecond UTC instant), non-ASCII text (UTF-8 encoding) and a null field (empty string), and
 * chains two items so the prevHash linkage is covered as well.
 */
class EvidenceChainGoldenTest {

    private val disputeId = UUID.fromString("7d1c2b8e-3a4f-4b6c-9d0e-1f2a3b4c5d6e")

    private val first = DisputeEvidence(
        id = UUID.fromString("11111111-2222-4333-8444-555555555555"),
        disputeId = disputeId,
        submittedBy = "operator-1",
        evidenceType = "RECEIPT",
        description = "Podepsaná účtenka — €42",
        fileReference = null,
        submittedAt = OffsetDateTime.parse("2026-03-14T15:09:26.535897932+02:00"),
    )

    private val second = DisputeEvidence(
        id = UUID.fromString("66666666-7777-4888-9999-aaaaaaaaaaaa"),
        disputeId = disputeId,
        submittedBy = "operator-2",
        evidenceType = "CHAT_LOG",
        description = "Support chat transcript",
        fileReference = "evidence/chat-log.txt",
        submittedAt = OffsetDateTime.parse("2026-03-14T13:10:00Z"),
    )

    @Test
    fun `record hashes match the literals computed on main`() {
        val a = EvidenceChain.append(first, null)
        val b = EvidenceChain.append(second, a)

        assertThat(a.recordHash).isEqualTo(FIRST_HASH)
        assertThat(b.prevHash).isEqualTo(FIRST_HASH)
        assertThat(b.recordHash).isEqualTo(SECOND_HASH)
        assertThat(EvidenceChain.verify(disputeId, listOf(a, b)).intact).isTrue()
    }

    private companion object {
        const val FIRST_HASH = "3234c10032456d1562f4ac9cdcd2dc3e6a476917db84895a81a4d4081ec99183"
        const val SECOND_HASH = "d83bcc3e9eef379e83861c99f16244501f0478cd5f8d67107e4c6e74c1314af1"
    }
}
