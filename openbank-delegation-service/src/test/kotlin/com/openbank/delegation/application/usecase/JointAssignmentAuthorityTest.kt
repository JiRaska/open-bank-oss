// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.StatutoryDelegationRuleReader
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import com.openbank.libs.audit.decision.InputDigest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class JointAssignmentAuthorityTest {
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val firm = UUID.randomUUID()
    private val ceremony = UUID.randomUUID()
    private val operation = "a".repeat(64)
    private val first = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val third = UUID.randomUUID()
    private val rule = StatutoryDelegationRule(
        firm, UUID.randomUUID(), UUID.randomUUID(), InputDigest.sha256(mapOf("case" to "fixture")),
        listOf(first, second, third).associateWith { UUID.randomUUID() }, now.plusSeconds(60), 2, 2,
        mapOf(first to setOf(0), second to setOf(1), third to setOf(0)),
    )
    private var currentRule: StatutoryDelegationRule? = rule
    private var grant: RetainedAssignmentAuthority? = retain()
    private val live = object : StatutoryDelegationRuleReader {
        override suspend fun current(principalPartyId: UUID) = currentRule?.takeIf {
            it.principalPartyId ==
                principalPartyId
        }
    }
    private val bank =
        JointAssignmentAuthority(LiveReceivablesGrant { _, _ -> grant }, live, Clock.fixed(now, ZoneOffset.UTC))

    private fun retain(
        people: List<UUID> = listOf(first, second),
        signed: List<UUID> = emptyList(),
        end: Instant = now.plusSeconds(45),
    ) = RetainedAssignmentAuthority(firm, ceremony, operation, UUID.randomUUID(), rule, people, signed, end)

    @Test
    fun `each retained signature advances to the exact next person`(): Unit = runBlocking {
        assertNotNull(bank.current(first, firm, ceremony, operation))
        assertNull(bank.current(second, firm, ceremony, operation))
        grant = retain(signed = listOf(first))
        assertNull(bank.current(first, firm, ceremony, operation))
        assertNotNull(bank.current(second, firm, ceremony, operation))
        grant = retain(signed = listOf(first, second))
        assertNull(bank.current(second, firm, ceremony, operation))
    }

    @Test
    fun `wrong offices duplicates and a misplaced receipt cannot satisfy joint representation`(): Unit = runBlocking {
        grant = retain(listOf(first, third))
        assertNull(bank.current(first, firm, ceremony, operation))
        grant = retain(listOf(first, second, second))
        assertNull(bank.current(first, firm, ceremony, operation))
        grant = retain(signed = listOf(second))
        assertNull(bank.current(second, firm, ceremony, operation))
    }

    @Test
    fun `a newly attested roster requires a new frozen operation even for identical people`(): Unit = runBlocking {
        val replaced = rule.mandatesByRepresentative + (second to UUID.randomUUID())
        currentRule = rule.copy(mandatesByRepresentative = replaced)
        assertNull(bank.current(first, firm, ceremony, operation))
        currentRule = rule
        val order = mutableListOf(first, second)
        grant = retain(order)
        order.reverse()
        assertNull(bank.current(second, firm, ceremony, operation))
        assertNotNull(bank.current(first, firm, ceremony, operation))
    }

    @Test
    fun `only the exact live joint evidence together with the separate product grant qualifies`(): Unit = runBlocking {
        assertNull(bank.current(first, firm, UUID.randomUUID(), operation))
        assertNull(bank.current(first, UUID.randomUUID(), ceremony, operation))
        assertNull(bank.current(first, firm, ceremony, "b".repeat(64)))
        currentRule = rule.copy(attestationId = UUID.randomUUID())
        assertNull(bank.current(first, firm, ceremony, operation))
        currentRule = null
        assertNull(bank.current(first, firm, ceremony, operation))
        currentRule = rule
        grant = retain(end = now)
        assertNull(bank.current(first, firm, ceremony, operation))
        grant = null
        assertNull(bank.current(first, firm, ceremony, operation))
    }

    @Test
    fun `revocation while KYB is being read stops the current signer`(): Unit = runBlocking {
        val authority = JointAssignmentAuthority(
            LiveReceivablesGrant { _, _ -> grant },
            object : StatutoryDelegationRuleReader {
                override suspend fun current(principalPartyId: UUID): StatutoryDelegationRule {
                    grant = null
                    return rule
                }
            },
            Clock.fixed(now, ZoneOffset.UTC),
        )
        assertNull(authority.current(first, firm, ceremony, operation))
    }

    @Test
    fun `reusing a revision cannot change retained authority during the KYB round trip`(): Unit = runBlocking {
        val original = checkNotNull(grant)
        fun changed(
            digest: String = operation,
            policy: StatutoryDelegationRule = rule,
            people: List<UUID> = original.signers,
            prefix: List<UUID> = emptyList(),
        ) = RetainedAssignmentAuthority(
            firm,
            ceremony,
            digest,
            original.revision,
            policy,
            people,
            prefix,
            original.validUntil,
        )

        val updates = listOf(
            changed(digest = "f".repeat(64)),
            changed(people = original.signers.reversed()),
            changed(prefix = listOf(first)),
            changed(policy = rule.copy(caseId = UUID.randomUUID())),
            retain(),
        )
        for (replacement in updates) {
            var reads = 0
            val source = LiveReceivablesGrant { _, _ -> if (++reads == 1) original else replacement }
            val bank = JointAssignmentAuthority(source, live, Clock.fixed(now, ZoneOffset.UTC))
            assertNull(bank.current(first, firm, ceremony, operation))
        }
    }

    @Test
    fun `a rehydrated decision with the exact same evidence can be used`(): Unit = runBlocking {
        val original = checkNotNull(grant)
        var reads = 0
        val source = LiveReceivablesGrant { _, _ ->
            reads++
            RetainedAssignmentAuthority(
                firm,
                ceremony,
                operation,
                original.revision,
                rule.copy(),
                original.signers,
                emptyList(),
                original.validUntil,
            )
        }
        val fresh = JointAssignmentAuthority(source, live, Clock.fixed(now, ZoneOffset.UTC))
        assertNotNull(fresh.current(first, firm, ceremony, operation))
        org.junit.jupiter.api.Assertions.assertEquals(2, reads)
    }

    @Test
    fun `a shared mutable office roster cannot change the approved evidence`(): Unit = runBlocking {
        val offices = rule.officeSlotsByRepresentative.mapValues { it.value.toMutableSet() }
        val mutableRule = rule.copy(officeSlotsByRepresentative = offices)
        grant = RetainedAssignmentAuthority(
            firm,
            ceremony,
            operation,
            UUID.randomUUID(),
            mutableRule,
            listOf(first, second),
            emptyList(),
            now.plusSeconds(45),
        )
        offices.getValue(first).add(1)
        currentRule = mutableRule
        assertNull(bank.current(first, firm, ceremony, operation))
    }

    @Test
    fun `missing case or attestation identity is not evidence even for a complete roster`(): Unit = runBlocking {
        for (incomplete in listOf(rule.copy(caseId = UUID(0, 0)), rule.copy(attestationId = UUID(0, 0)))) {
            currentRule = incomplete
            grant = RetainedAssignmentAuthority(
                firm,
                ceremony,
                operation,
                UUID.randomUUID(),
                incomplete,
                listOf(first, second),
                emptyList(),
                now.plusSeconds(45),
            )
            assertNull(bank.current(first, firm, ceremony, operation))
        }
    }
}
