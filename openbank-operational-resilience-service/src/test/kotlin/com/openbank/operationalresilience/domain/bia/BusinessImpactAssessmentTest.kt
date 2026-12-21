// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.bia

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class BusinessImpactAssessmentTest {
    private val targets =
        RecoveryTargets(Duration.ofHours(8), Duration.ofHours(4), Duration.ofHours(1), "Priority payments")
    private val impact =
        ImpactAtDuration(Duration.ofHours(1), "Loss", "Delayed service", "Unknown", "Backlog", "Unknown")
    private fun draft() = BusinessImpactAssessment(
        id = "assessment-1", functionId = "payments", entityId = "bank", establishmentId = "branch",
        revision = 1, ownerId = "owner",
        state = AssessmentState.DRAFT, impactCurve = listOf(impact), targets = targets,
        assumptions = "Working alternative channel", sourceGraphVersion = "graph-1",
    )

    @Test
    fun `assessment requires separate reviewer and retains approval after supersession`() {
        val submitted = draft().submit("maker")
        assertThrows(IllegalArgumentException::class.java) { submitted.approve("maker", Instant.EPOCH) }
        val approved = submitted.approve("checker", Instant.EPOCH)
        val superseded = approved.supersede()
        assertEquals(AssessmentState.SUPERSEDED, superseded.state)
        assertEquals("checker", superseded.approvedBy)
        assertThrows(IllegalStateException::class.java) { approved.approve("other", Instant.EPOCH) }
    }

    @Test
    fun `incomplete assessment cannot be submitted`() {
        assertThrows(IllegalArgumentException::class.java) { draft().copy(impactCurve = emptyList()).submit("maker") }
        assertThrows(IllegalArgumentException::class.java) { draft().copy(sourceGraphVersion = null).submit("maker") }
        assertThrows(IllegalArgumentException::class.java) { draft().copy(targets = null).submit("maker") }
    }

    @Test
    fun `targets reject recovery beyond tolerable disruption`() {
        assertThrows(IllegalArgumentException::class.java) {
            RecoveryTargets(Duration.ofHours(1), Duration.ofHours(2), null, "Service")
        }
    }

    @Test
    fun `duplicate time bands and forged self approval are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { draft().copy(impactCurve = listOf(impact, impact)) }
        assertThrows(IllegalArgumentException::class.java) {
            draft().copy(
                state = AssessmentState.APPROVED,
                submittedBy = "maker",
                approvedBy = "maker",
                approvedAt = Instant.EPOCH,
            )
        }
    }
}
