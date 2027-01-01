// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.case.CreateLegalCase
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.legalprocess.case.LegalInstrumentSnapshot
import com.openbank.legalprocess.case.PostgresLegalCaseStore
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.RestrictionDisposition
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * End to end over the real routes, a real Postgres, the real relay, a WireMock ledger + token
 * endpoint and the in-memory Kafka connector: confirm -> outbox rows -> ledger PUT as
 * `openbank-legal-process` + snapshot on openbank.restriction.snapshots; release; four-eyes refusals.
 */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
@QuarkusTestResource(value = LedgerWireMockResource::class, restrictToAnnotatedClass = true)
class LegalRestrictionEffectIT {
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

    @Inject
    lateinit var identity: LedgerRestrictionIdentity

    @Inject
    @field:Any
    lateinit var connector: InMemoryConnector

    @TestHTTPResource("/api/v1/legal-cases")
    lateinit var url: URI

    private val client = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val wiremock get() = checkNotNull(LedgerWireMockResource.server)

    @BeforeEach
    fun reset() {
        settings.evidence.put(EVIDENCE_KEY, EVIDENCE_BYTES, LocalDate.now().plusYears(1))
        connector.sink<String>("restriction-snapshots-out").clear()
        wiremock.resetRequests()
        wiremock.stubFor(
            put(urlPathMatching("/api/v1/ledger/restrictions/.*"))
                .withHeader("Authorization", equalTo("Bearer ${LedgerWireMockResource.TOKEN}"))
                .willReturn(okOutcome("APPLY")),
        )
    }

    @Test
    fun `a scoped effect read cannot enumerate another ordinary case even with clearance`() {
        val (caseId, instrumentId, _) = newCase()
        val other = newCase().first
        val hold = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        val scoped = LegalCaseActor("scoped-reader", restrictedClearance = true, restrictedCaseId = caseId)
        assertEquals(hold.restrictionId, effects.list(scoped, caseId).single().restrictionId)
        assertThrows(RestrictionEffectMissing::class.java) { effects.list(scoped, other) }
        assertTrue(effects.list(MAKER_ACTOR, other).isEmpty())
    }

    @Test
    @TestSecurity(user = CHECKER, roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "subject-checker"), Claim(key = "preferred_username", value = CHECKER),
        ],
    )
    @Suppress("LongMethod") // one end-to-end story: hold, both targets, release, finality
    fun `confirmed hold and release reach the ledger as its own identity and the topic stripped`() {
        val (caseId, instrumentId, _) = newCase()
        val accountId = Ids.randomId()
        val proposed = effects.propose(
            MAKER_ACTOR,
            ProposeRestriction(
                caseId,
                instrumentId,
                null,
                0,
                EffectScope(EffectScopeType.POCKET, accountId, CurrencyCode.of("CZK")),
                RestrictionDisposition.HOLD,
                EffectExtent.Limited(BigDecimal("1500.00"), CurrencyCode.of("CZK")),
            ),
        )
        val id = proposed.restrictionId
        assertTrue(proposed.effectPending)
        assertEquals(0L, outboxRows(id), "a proposal alone emits nothing")

        val confirmed = confirm(caseId, id, 1, proposed.revisions.single().contentSha256)
        assertEquals(200, confirmed.statusCode(), confirmed.body())
        assertTrue(tree(confirmed)["effectPending"].asBoolean(), "pending until both targets delivered it")
        assertEquals(2L, outboxRows(id), "the confirming transaction writes LEDGER and TOPIC rows")

        relay.tick()

        val ledgerCall = wiremock.findAll(putRequestedFor(urlEqualTo("/api/v1/ledger/restrictions/$id"))).single()
        assertEquals("Bearer ${LedgerWireMockResource.TOKEN}", ledgerCall.getHeader("Authorization"))
        val ledgerBody = json.readTree(ledgerCall.bodyAsString)
        assertEquals(LEDGER_FIELDS, ledgerBody.fieldNames().asSequence().toSet())
        assertEquals("LEGAL", ledgerBody["source"].asText())
        assertEquals("ENFORCEMENT", ledgerBody["legalKind"].asText())
        assertEquals("HOLD", ledgerBody["disposition"].asText())
        assertEquals(0, BigDecimal("1500").compareTo(ledgerBody["amount"]["value"].decimalValue()))

        val sink = connector.sink<String>("restriction-snapshots-out")
        val record = sink.received().single()
        val key = record.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow().key
        assertEquals(id.toString(), key, "keyed by restrictionId for compaction and per-restriction order")
        val snapshot = json.readTree(record.payload)
        assertEquals(LEDGER_FIELDS + setOf("restrictionId", "watermark"), snapshot.fieldNames().asSequence().toSet())
        assertNoCaseData(snapshot)
        assertEquals(1, snapshot["schemaVersion"].asInt())
        assertEquals(1L, snapshot["revision"].asLong())

        val delivered = effects.list(MAKER_ACTOR, caseId).single()
        assertFalse(delivered.effectPending)
        assertEquals(setOf("APPLY", "ACKED"), delivered.deliveries.map { it.outcome }.toSet())

        // Release: a new revision under four eyes; a RELEASE tombstone, never a deletion.
        val release = effects.propose(
            MAKER_ACTOR,
            ProposeRestriction(caseId, instrumentId, id, 1, null, RestrictionDisposition.RELEASE, null),
        )
        val releaseDigest = release.revisions.last().contentSha256
        assertEquals(200, confirm(caseId, id, 2, releaseDigest).statusCode())
        relay.tick()
        val releaseBody = json.readTree(
            wiremock.findAll(putRequestedFor(urlEqualTo("/api/v1/ledger/restrictions/$id"))).last().bodyAsString,
        )
        assertEquals("RELEASE", releaseBody["disposition"].asText())
        assertTrue(releaseBody["amount"].isNull)
        assertEquals(2L, releaseBody["revision"].asLong())
        assertEquals("RELEASE", json.readTree(sink.received().last().payload)["disposition"].asText())

        // A released restriction is final.
        assertThrows(RestrictionEffectConflict::class.java) {
            effects.propose(
                MAKER_ACTOR,
                ProposeRestriction(
                    caseId,
                    instrumentId,
                    id,
                    2,
                    null,
                    RestrictionDisposition.HOLD,
                    EffectExtent.Full,
                ),
            )
        }
    }

    @Test
    @TestSecurity(user = MAKER, roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "subject-maker"), Claim(key = "preferred_username", value = MAKER),
        ],
    )
    fun `the proposer cannot confirm their own proposal and nothing is emitted`() {
        val (caseId, instrumentId, _) = newCase()
        val proposed = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        val response = confirm(caseId, proposed.restrictionId, 1, proposed.revisions.single().contentSha256)
        assertEquals(403, response.statusCode())
        assertEquals(0L, outboxRows(proposed.restrictionId))
        relay.tick()
        assertTrue(wiremock.findAll(putRequestedFor(urlPathMatching("/api/v1/ledger/restrictions/.*"))).isEmpty())
    }

    @Test
    @TestSecurity(user = CHECKER, roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "subject-checker"), Claim(key = "preferred_username", value = CHECKER),
        ],
    )
    fun `a confirmation of a different digest or a revised instrument is refused`() {
        val (caseId, instrumentId, snapshot) = newCase()
        val proposed = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        assertEquals(409, confirm(caseId, proposed.restrictionId, 1, "0".repeat(64)).statusCode())
        cases.reviseInstrument(caseId, instrumentId, MAKER_ACTOR, 1, snapshot.copy(packRevision = "cz-2026.2"))
        val stale = confirm(caseId, proposed.restrictionId, 1, proposed.revisions.single().contentSha256)
        assertEquals(409, stale.statusCode(), "the checker must review terms that rest on the current instrument")
        assertEquals(0L, outboxRows(proposed.restrictionId))
    }

    @Test
    fun `a machine identity can neither propose nor confirm and the table refuses it too`() {
        val (caseId, instrumentId, _) = newCase()
        assertThrows(FourEyesViolation::class.java) {
            effects.propose(
                LegalCaseActor("service-account-openbank-legal-process", false, personSub = "subject-machine"),
                accountHold(caseId, instrumentId),
            )
        }
        val proposed = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        assertThrows(FourEyesViolation::class.java) {
            effects.confirm(
                LegalCaseActor("service-account-openbank-legal-process", false, personSub = "subject-machine"),
                caseId,
                proposed.restrictionId,
                1,
                proposed.revisions.single().contentSha256,
                Instant.now(),
            )
        }
        // The CHECKs hold even for a writer that bypasses the domain.
        val sql = "UPDATE legal_restriction_revision SET confirmed_by = ?, confirmed_at = now() " +
            "WHERE restriction_id = ?"
        listOf(MAKER, "service-account-openbank-legal-process").forEach { who ->
            assertThrows(java.sql.SQLException::class.java) {
                dataSource.connection.use { db ->
                    db.prepareStatement(sql).use {
                        it.setString(1, who)
                        it.setObject(2, proposed.restrictionId)
                        it.executeUpdate()
                    }
                }
            }
        }
    }

    @Test
    fun `the proposer is recognised by either identifier and another person confirms`() {
        val (caseId, instrumentId, _) = newCase()
        val proposed = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        val renamed = LegalCaseActor("legal-maker-renamed", false, personSub = "subject-maker")
        val formerName = LegalCaseActor(MAKER, false, personSub = "subject-other")
        val unnamed = LegalCaseActor(CHECKER, false)
        listOf(renamed, formerName, unnamed).forEach { who ->
            assertThrows(FourEyesViolation::class.java, { confirmAs(who, caseId, proposed) }, who.toString())
        }
        assertThrows(FourEyesViolation::class.java) {
            effects.propose(LegalCaseActor(MAKER, false), accountHold(caseId, instrumentId))
        }
        // The CHECK holds for a writer that bypasses the domain, and the recorded proposer is frozen.
        listOf(
            "confirmed_by_sub = proposed_by_sub",
            "confirmed_by_sub = 'subject-checker', proposed_by_sub = 'subject-else'",
        ).forEach { change ->
            assertThrows(java.sql.SQLException::class.java, {
                sql(
                    "UPDATE legal_restriction_revision SET confirmed_by = 'x', confirmed_at = now(), $change " +
                        "WHERE restriction_id = '${proposed.restrictionId}'",
                )
            }, change)
        }
        assertEquals(1L, confirmAs(CHECKER_ACTOR, caseId, proposed).confirmedRevision)
    }

    @Test
    fun `a proposal recorded without a sub is never confirmed and the next revision replaces it`() {
        val (caseId, instrumentId, _) = newCase()
        val proposed = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        val id = proposed.restrictionId
        fun next(disposition: RestrictionDisposition) = effects.propose(
            LegalCaseActor("legal-second-maker", false, personSub = "subject-second-maker"),
            ProposeRestriction(
                caseId,
                instrumentId,
                id,
                1,
                null,
                disposition,
                EffectExtent.Full.takeIf { disposition == RestrictionDisposition.HOLD },
            ),
        )
        assertThrows(RestrictionEffectConflict::class.java) { next(RestrictionDisposition.HOLD) }
        sql(
            "ALTER TABLE legal_restriction_revision DISABLE TRIGGER USER; " +
                "UPDATE legal_restriction_revision SET proposed_by_sub = NULL WHERE restriction_id = '$id'; " +
                "ALTER TABLE legal_restriction_revision ENABLE TRIGGER USER",
        )
        assertThrows(FourEyesViolation::class.java) { confirmAs(CHECKER_ACTOR, caseId, proposed) }
        assertThrows(IllegalArgumentException::class.java) { next(RestrictionDisposition.RELEASE) }
        val replaced = next(RestrictionDisposition.HOLD)
        // Who proposed the replaced revision stays excluded, by username.
        assertThrows(FourEyesViolation::class.java) { confirmAs(MAKER_ACTOR, caseId, replaced) }
        assertEquals(2L, confirmAs(CHECKER_ACTOR, caseId, replaced).confirmedRevision)
        assertEquals(2L, outboxRows(id), "only the replacement is delivered")
    }

    @Test
    fun `an information request produces no restriction`() {
        val (caseId, instrumentId, _) = newCase(kind = LegalInstrumentKind.INFO_REQUEST)
        assertThrows(IllegalArgumentException::class.java) {
            effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        }
    }

    @Test
    @TestSecurity(user = CHECKER, roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "subject-checker"), Claim(key = "preferred_username", value = CHECKER),
        ],
    )
    fun `ledger outage retries and a ledger conflict is terminal and alerted`() {
        val (caseId, instrumentId, _) = newCase()
        val first = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        assertEquals(200, confirm(caseId, first.restrictionId, 1, first.revisions.single().contentSha256).statusCode())
        wiremock.stubFor(
            put(
                urlEqualTo("/api/v1/ledger/restrictions/${first.restrictionId}"),
            ).willReturn(aResponse().withStatus(503)),
        )
        relay.tick()
        val retried = ledgerRow(first.restrictionId)
        assertEquals(listOf(1, 0, 0), retried, "attempted once, not delivered, not failed")

        val second = effects.propose(MAKER_ACTOR, accountHold(caseId, instrumentId))
        assertEquals(
            200,
            confirm(caseId, second.restrictionId, 1, second.revisions.single().contentSha256).statusCode(),
        )
        wiremock.stubFor(
            put(
                urlEqualTo("/api/v1/ledger/restrictions/${second.restrictionId}"),
            ).willReturn(aResponse().withStatus(409)),
        )
        relay.tick()
        assertEquals(listOf(1, 0, 1), ledgerRow(second.restrictionId), "a 409 is never retried blindly")
        assertTrue(effects.failedCount() >= 1)
        assertTrue(gaugeValues("openbank.legal.process.restriction.outbox.failed").isNotEmpty())
        assertTrue(effects.list(MAKER_ACTOR, caseId).all { it.effectPending })
    }

    @Test
    fun `the ledger still blocks nothing on a legal restriction`() {
        // ADR-0397 D2 staged activation: LEGAL restrictions are projected but not enforced until
        // Balance-funded permits (S2b) exist. This PR must not change that.
        val ledgerConfig = Files.readString(Path.of(System.getProperty("openbank.test.ledger-config")))
        assertTrue(Regex("""(?m)^\s*legal-enforcement-enabled:\s*false\s*$""").containsMatchIn(ledgerConfig))
        assertTrue(identity.configured)
        assertTrue(gaugeValues("openbank.legal.process.ledger.restriction.identity.configured").isNotEmpty())
    }

    // Micrometer keeps the FIRST gauge registered under an id for the JVM, so after another Quarkus
    // app in this test JVM (LedgerRestrictionIdentityFailClosedIT) the gauge reads that app's bean.
    // Values are asserted on the live bean/store here and on the gauge in that first-running class.
    private fun gaugeValues(name: String): List<Double> = registry.find(name).gauges().map { it.value() }

    private fun accountHold(caseId: UUID, instrumentId: UUID) = ProposeRestriction(
        caseId,
        instrumentId,
        null,
        0,
        EffectScope(EffectScopeType.ACCOUNT, Ids.randomId(), null),
        RestrictionDisposition.HOLD,
        EffectExtent.Full,
    )

    private fun newCase(
        kind: LegalInstrumentKind = LegalInstrumentKind.ENFORCEMENT,
    ): Triple<UUID, UUID, LegalInstrumentSnapshot> {
        val snapshot = LegalInstrumentSnapshot(
            kind = kind,
            jurisdiction = "CZ",
            subjectPartyId = Ids.randomId(),
            issuedAt = Instant.parse("2026-12-01T08:00:00Z"),
            servedAt = Instant.parse("2026-12-02T09:00:00Z"),
            publishedAt = null,
            triggerAt = Instant.parse("2026-12-02T09:00:00Z"),
            knownAt = Instant.parse("2026-12-03T10:00:00Z"),
            authorityReference = "EX-2026-1",
            evidenceReference = EVIDENCE_KEY,
            evidenceDigest = sha256Hex(EVIDENCE_BYTES),
            packRevision = "cz-2026.1",
            reviewData = mapOf("authorityReference" to "EX-2026-1"),
        )
        val view = cases.create(MAKER_ACTOR, CreateLegalCase("EFFECT-${Ids.randomId()}", false, snapshot))
        return Triple(view.caseId, view.instruments.single().instrumentId, snapshot)
    }

    private fun confirm(caseId: UUID, restrictionId: UUID, revision: Long, digest: String): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(URI.create("$url/$caseId/restrictions/$restrictionId/confirmation"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"revision":$revision,"contentSha256":"$digest"}"""))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun confirmAs(actor: LegalCaseActor, caseId: UUID, proposed: RestrictionEffectView) =
        proposed.revisions.last().let {
            effects.confirm(actor, caseId, proposed.restrictionId, it.revision, it.contentSha256, Instant.now())
        }

    private fun sql(statement: String) = dataSource.connection.use { db ->
        db.createStatement().use { it.execute(statement) }
    }

    private fun tree(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

    private fun assertNoCaseData(node: JsonNode) {
        val text = node.toString()
        listOf("reasonCode", "EX-2026-1", "representationRef", "caseId", "authority", "evidence").forEach {
            assertFalse(text.contains(it), "snapshot leaks $it")
        }
    }

    private fun outboxRows(id: UUID): Long = dataSource.connection.use { db ->
        db.prepareStatement("SELECT count(*) FROM legal_restriction_outbox WHERE restriction_id = ?").use {
            it.setObject(1, id)
            it.executeQuery().use { r ->
                r.next()
                r.getLong(1)
            }
        }
    }

    private fun ledgerRow(id: UUID): List<Int> = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT attempt_count, (delivered_at IS NOT NULL)::int, (failed_at IS NOT NULL)::int " +
                "FROM legal_restriction_outbox WHERE restriction_id = ? AND target = 'LEDGER'",
        ).use {
            it.setObject(1, id)
            it.executeQuery().use { r ->
                r.next()
                listOf(r.getInt(1), r.getInt(2), r.getInt(3))
            }
        }
    }

    private companion object {
        const val MAKER = "legal-maker"
        const val CHECKER = "legal-checker"
        const val EVIDENCE_KEY = "evidence/effect.zfo"
        val EVIDENCE_BYTES = byteArrayOf(4, 5, 6)
        val MAKER_ACTOR = LegalCaseActor(MAKER, false, personSub = "subject-maker")
        val CHECKER_ACTOR = LegalCaseActor(CHECKER, false, personSub = "subject-checker")
        val LEDGER_FIELDS = setOf(
            "schemaVersion", "revision", "source", "scope", "legalKind", "disposition", "amount", "tippingOff",
            "contentSha256",
        )

        fun okOutcome(outcome: String) = aResponse().withHeader("Content-Type", "application/json")
            .withBody("""{"outcome":"$outcome","accountRevision":1}""")
    }
}
