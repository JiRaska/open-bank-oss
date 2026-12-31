// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

// Every column is named explicitly (entity-column-names): Postgres folds `vulnId` to `vulnid`.

@Entity
@Table(name = "vuln_findings")
class VulnFindingEntity {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    lateinit var id: UUID

    @Column(name = "fingerprint", nullable = false)
    lateinit var fingerprint: String

    @Column(name = "vuln_id", nullable = false)
    lateinit var vulnId: String

    @Column(name = "disposition", nullable = false)
    lateinit var disposition: String

    @Column(name = "advisory_url", nullable = false)
    lateinit var advisoryUrl: String

    @Column(name = "advisory_sha256")
    var advisorySha256: String? = null

    @Column(name = "matched_on", nullable = false)
    lateinit var matchedOn: String

    @Column(name = "affected_images", nullable = false, columnDefinition = "TEXT")
    lateinit var affectedImages: String

    /** Written by the model from untrusted advisory text; readers must show it as such. */
    @Column(name = "note_summary", columnDefinition = "TEXT")
    var noteSummary: String? = null

    @Column(name = "note_mitigation", columnDefinition = "TEXT")
    var noteMitigation: String? = null

    @Column(name = "model_id")
    var modelId: String? = null

    @Column(name = "prompt_hash")
    var promptHash: String? = null

    @Column(name = "tool_calls", nullable = false)
    lateinit var toolCalls: String

    @Column(name = "policy_decision", nullable = false)
    lateinit var policyDecision: String

    @Column(name = "recorded_at", nullable = false)
    lateinit var recordedAt: Instant
}

@Entity
@Table(name = "vuln_runs")
class VulnRunEntity {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    lateinit var id: UUID

    @Column(name = "started_at", nullable = false)
    lateinit var startedAt: Instant

    /** Null until the run ends: a crashed run stays visibly unfinished. */
    @Column(name = "finished_at")
    var finishedAt: Instant? = null

    @Column(name = "outcome")
    var outcome: String? = null

    @Column(name = "reason")
    var reason: String? = null
}

/** One row per CVE examined per run — the lookup-rotation record and the audit of what was NOT recorded. */
@Entity
@Table(name = "vuln_examinations")
class VulnExaminationEntity {
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    lateinit var id: UUID

    @Column(name = "vuln_id", nullable = false)
    lateinit var vulnId: String

    @Column(name = "outcome", nullable = false)
    lateinit var outcome: String

    @Column(name = "examined_at", nullable = false)
    lateinit var examinedAt: Instant
}
