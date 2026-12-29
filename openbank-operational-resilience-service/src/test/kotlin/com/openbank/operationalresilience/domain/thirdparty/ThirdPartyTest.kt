// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.thirdparty

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.StaffIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ThirdPartyTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val validity = Validity(now, null)
    private fun provider(id: UUID, identifiers: Set<ExternalIdentifier>, period: Validity = validity) =
        ProviderRevision(
            id, 1, "Synthetic provider", null, null, identifiers, emptySet(), period, "source-revision",
        )

    @Test
    fun `identity collision requires an exact scoped identifier and overlapping period`() {
        val identifier = ExternalIdentifier("EU", "LEI", "synthetic-id")
        val id = UUID.randomUUID()
        val exact = provider(id, setOf(identifier))
        val candidate = provider(UUID.randomUUID(), setOf(identifier))
        val differentScheme = provider(UUID.randomUUID(), setOf(identifier.copy(scheme = "EUID")))
        val expired = provider(UUID.randomUUID(), setOf(identifier), Validity(now.minusSeconds(30), now))
        assertEquals(setOf(id), findIdentityCollisions(candidate, listOf(exact, differentScheme, expired)))
        assertEquals(emptySet<UUID>(), findIdentityCollisions(candidate.copy(identifiers = emptySet()), listOf(exact)))
    }

    @Test
    fun `validity uses half open boundaries`() {
        val end = now.plusSeconds(10)
        val period = Validity(now, end)
        assertEquals(true, period.contains(now))
        assertEquals(false, period.contains(end))
        assertEquals(false, period.overlaps(Validity(end, null)))
        assertThrows(IllegalArgumentException::class.java) { Validity(now, now) }
    }

    @Test
    fun `unknown classifications and same person approval fail closed`() {
        val draft = ArrangementRevision(
            UUID.randomUUID(), 1, ArrangementScope("bank", "branch"), "bank", UUID.randomUUID(), "service",
            ServiceKind.UNKNOWN, OutsourcingClassification.UNKNOWN, IntraGroupClassification.UNKNOWN,
            "owner", validity, "contract-revision",
        )
        val maker = StaffIdentity("maker-account", "person-1", false)
        val samePerson = StaffIdentity("other-account", "person-1", true)
        val checker = StaffIdentity("checker-account", "person-2", true)
        val submitted = draft.submit(maker)
        assertThrows(Conflict::class.java) { submitted.approve(samePerson) }
        assertThrows(AccessDenied::class.java) { submitted.approve(checker.copy(strongAuth = false)) }
        assertThrows(IllegalArgumentException::class.java) { submitted.approve(checker) }
        val classified = draft.copy(
            serviceKind = ServiceKind.ICT,
            outsourcing = OutsourcingClassification.OUTSOURCING,
            intraGroup = IntraGroupClassification.EXTERNAL,
        ).submit(maker).approve(checker).activate(checker)
        assertEquals(ArrangementState.ACTIVE, classified.state)
        assertEquals(ArrangementState.TERMINATED, classified.terminate(checker).state)
        assertThrows(Conflict::class.java) { classified.submit(checker) }
    }
}
