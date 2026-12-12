// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.case.CreateLegalCase
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.legalprocess.case.LegalInstrumentSnapshot
import com.openbank.legalprocess.case.PostgresLegalCaseStore
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.restriction.RestrictionDisposition
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import javax.sql.DataSource

/**
 * The deployed secret ref is optional. Without it the service boots, reports the gauge 0, and a
 * confirmed revision stays effect-pending: no token request, no ledger call, no other identity.
 */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
@QuarkusTestResource(value = LedgerWireMockNoSecretResource::class, restrictToAnnotatedClass = true)
class LedgerRestrictionIdentityFailClosedIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    internal lateinit var settings: ReplySettings

    @Inject
    internal lateinit var cases: PostgresLegalCaseStore

    @Inject
    internal lateinit var effects: PostgresRestrictionEffectStore

    @Inject
    lateinit var relay: RestrictionOutboxRelay

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `without its own credential the ledger lane fails closed and stays effect pending`() {
        assertTrue(
            0.0 in
                registry.find("openbank.legal.process.ledger.restriction.identity.configured").gauges().map {
                    it.value()
                },
        )
        settings.evidence.put("evidence/closed.zfo", BYTES, LocalDate.now().plusYears(1))
        val case = cases.create(
            MAKER,
            CreateLegalCase(
                "CLOSED-${Ids.randomId()}",
                false,
                LegalInstrumentSnapshot(
                    LegalInstrumentKind.ENFORCEMENT, "CZ", Ids.randomId(), Instant.parse("2026-12-01T08:00:00Z"),
                    Instant.parse("2026-12-02T09:00:00Z"), null, Instant.parse("2026-12-02T09:00:00Z"),
                    Instant.parse("2026-12-03T10:00:00Z"), "EX-1", "evidence/closed.zfo", sha256Hex(BYTES), "cz-2026.1",
                    mapOf("k" to "v"),
                ),
            ),
        )
        val proposed = effects.propose(
            MAKER,
            ProposeRestriction(
                case.caseId,
                case.instruments.single().instrumentId,
                null,
                0,
                EffectScope(EffectScopeType.ACCOUNT, Ids.randomId(), null),
                RestrictionDisposition.HOLD,
                EffectExtent.Full,
            ),
        )
        effects.confirm(
            LegalCaseActor("legal-checker", false),
            case.caseId,
            proposed.restrictionId,
            1,
            proposed.revisions.single().contentSha256,
            Instant.now(),
        )
        val wiremock = checkNotNull(LedgerWireMockResource.server)
        wiremock.resetRequests()
        relay.tick()
        assertTrue(wiremock.findAll(anyRequestedFor(anyUrl())).isEmpty(), "no token request, no ledger call")
        val view = effects.list(MAKER, case.caseId).single()
        assertTrue(view.effectPending)
        val ledger = view.deliveries.single { it.target == OutboxTarget.LEDGER }
        assertEquals(0, ledger.attempts, "not even attempted")
        assertTrue(
            1.0 in
                registry.find(
                    "openbank.legal.process.restriction.outbox.pending",
                ).tag("target", "ledger").gauges().map {
                    it.value()
                },
        )
    }

    private companion object {
        val MAKER = LegalCaseActor("legal-maker", false)
        val BYTES = byteArrayOf(7, 8, 9)
    }
}
