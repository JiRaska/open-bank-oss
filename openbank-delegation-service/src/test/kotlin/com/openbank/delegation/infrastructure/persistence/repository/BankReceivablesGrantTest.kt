// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.delegation.application.port.out.StatutoryDelegationRuleReader
import com.openbank.delegation.application.usecase.AssignmentStep
import com.openbank.delegation.application.usecase.JointAssignmentAuthority
import com.openbank.delegation.application.usecase.LiveReceivablesGrant
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import com.openbank.libs.audit.decision.InputDigest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class BankReceivablesGrantTest {
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val business = UUID.randomUUID()
    private val ceremony = UUID.randomUUID()
    private val first = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC)
    private val rule = StatutoryDelegationRule(
        business,
        UUID.randomUUID(),
        UUID.randomUUID(),
        InputDigest.sha256(mapOf("case" to "fixture")),
        listOf(first, second).associateWith { UUID.randomUUID() },
        clock.instant().plusSeconds(120),
    )
    private val reader = object : StatutoryDelegationRuleReader {
        override suspend fun current(principalPartyId: UUID) = rule.takeIf { principalPartyId == business }
    }
    private val binding = "a".repeat(64)
    private val reservation = AssignmentStep(UUID.randomUUID(), "e".repeat(64), "f".repeat(64), UUID.randomUUID())
    private fun payload(
        approved: List<UUID> = emptyList(),
        activeBinding: String = binding,
        policy: StatutoryDelegationRule = rule,
        step: AssignmentStep = reservation,
    ) = mapper.writeValueAsString(
        mapOf(
            "business" to business,
            "ceremony" to ceremony,
            "binding" to activeBinding,
            "revision" to revision,
            "document" to step.document,
            "original" to step.originalSha256,
            "agreement" to step.agreementBinding,
            "challenge" to step.challenge,
            "policy" to policy,
            "validUntil" to "2026-12-01T10:01:00+00:00",
            "signers" to listOf(first, second),
            "approved" to approved,
        ),
    )

    @Test
    fun `a retained document receipt advances only the next statutory signer`(): Unit = runBlocking {
        var row = payload()
        val grants = LiveReceivablesGrant { firm, id -> decodeGrant(mapper, row, firm, id) }
        val authority = JointAssignmentAuthority(grants, reader, clock)
        assertEquals(revision, authority.current(first, business, ceremony, binding)?.revision)
        assertNull(authority.current(second, business, ceremony, binding))
        val nextBinding = "b".repeat(64)
        val next = reservation.copy(challenge = UUID.randomUUID())
        row = payload(listOf(first), nextBinding, step = next)
        assertNull(authority.forSigning(second, business, ceremony, nextBinding, reservation))
        assertEquals(revision, authority.forSigning(second, business, ceremony, nextBinding, next)?.revision)
        assertNull(authority.current(second, business, ceremony, binding))
        assertEquals(listOf(first), authority.current(second, business, ceremony, nextBinding)?.approvedPrefix)
        assertNull(authority.current(first, business, ceremony, binding))
        row = payload(listOf(second))
        assertNull(authority.current(second, business, ceremony, binding))
        row = payload(listOf(first, second))
        assertNull(authority.current(first, business, ceremony, binding))
    }

    @Test
    fun `the operation alone cannot stand in for the bank PDF and the original challenge`(): Unit = runBlocking {
        var row = payload()
        val grants = LiveReceivablesGrant { firm, id -> decodeGrant(mapper, row, firm, id) }
        val authority = JointAssignmentAuthority(grants, reader, clock)
        assertEquals(revision, authority.forSigning(first, business, ceremony, binding, reservation)?.revision)
        val variants = listOf(
            reservation.copy(document = UUID.randomUUID()),
            reservation.copy(challenge = UUID.randomUUID()),
            reservation.copy(originalSha256 = "c".repeat(64)),
            reservation.copy(agreementBinding = "d".repeat(64)),
        )
        for (different in variants) {
            assertNull(authority.forSigning(first, business, ceremony, binding, different))
            row = payload()
            var reads = 0
            val changing = LiveReceivablesGrant { firm, id ->
                if (++reads == 2) row = payload(step = different)
                decodeGrant(mapper, row, firm, id)
            }
            assertNull(
                JointAssignmentAuthority(
                    changing,
                    reader,
                    clock,
                ).forSigning(first, business, ceremony, binding, reservation),
            )
        }
    }

    @Test
    fun `an unrelated company ceremony or policy never materializes a mandate`() {
        assertNull(decodeGrant(mapper, payload(), UUID.randomUUID(), ceremony))
        assertNull(decodeGrant(mapper, payload(), business, UUID.randomUUID()))
        assertNull(
            decodeGrant(mapper, payload(policy = rule.copy(principalPartyId = UUID.randomUUID())), business, ceremony),
        )
    }
}
