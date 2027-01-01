// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.integration

import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.case.CreateLegalCase
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.legalprocess.case.LegalInstrumentSnapshot
import com.openbank.legalprocess.case.PostgresLegalCaseStore
import com.openbank.legalprocess.effect.EffectExtent
import com.openbank.legalprocess.effect.EffectScope
import com.openbank.legalprocess.effect.EffectScopeType
import com.openbank.legalprocess.effect.PostgresRestrictionEffectStore
import com.openbank.legalprocess.effect.ProposeRestriction
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.testing.trace.RecordingSpanExporter
import com.openbank.libs.testing.trace.TraceContractProfile
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The observable distributed shape of confirming a legal restriction under four eyes.
 *
 * A confirmation is the highest-stakes write this service makes: the UPDATE of
 * `legal_restriction_revision`/`legal_restriction`, the two outbox INSERTs (LEDGER + TOPIC) and
 * the `legal_case_audit` INSERT are the announcement a court-ordered account hold takes effect.
 * The spans asserted here are the service's OWN — Quarkus' OpenTelemetry auto-instrumentation
 * produces them for the real HTTP request and the real Postgres writes; the recorder only adds an
 * in-memory `SpanProcessor` so a contract can read what an OTLP collector would receive. Nothing
 * asserted here is created by the test, so every assertion can fail.
 *
 * `requiresSameTraceAs` is the load-bearing one: it says the confirm transaction's writes happened
 * *inside* the trace of the HTTP request that announced them. A confirmation that answers 200
 * while its outbox rows land in a trace of their own is a court order the bank applied with no
 * observable causal link to the request that confirmed it — exactly the gap the evidence matrix
 * lists trace as for this module.
 *
 * The case and the proposal are seeded through the stores (not over HTTP) so the recorded window
 * contains exactly the one request under contract; the relay is disabled so no background send
 * deposits sibling outbox spans in a trace of its own.
 */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = LegalProcessTraceContractIT.DB_NAME)],
)
@TestProfile(LegalProcessTraceContractIT.LegalProcessTraceProfile::class)
class LegalProcessTraceContractIT {

    class LegalProcessTraceProfile : TraceContractProfile() {
        override fun extraConfigOverrides(): Map<String, String> = mapOf(
            // The relay's background ledger sends would deposit outbox spans in traces this
            // contract never asked about; the confirm request is the only writer under contract.
            "legal.restriction.relay.enabled" to "false",
        )
    }

    @Inject
    internal lateinit var cases: PostgresLegalCaseStore

    @Inject
    internal lateinit var effects: PostgresRestrictionEffectStore

    @Inject
    internal lateinit var settings: ReplySettings

    @Inject
    lateinit var exporter: RecordingSpanExporter

    @Test
    @TestSecurity(user = CHECKER, roles = [LEGAL_APPROVER])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "client_id", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "subject-checker"), Claim(key = "preferred_username", value = CHECKER),
        ],
    )
    fun `confirming a restriction keeps the effect writes inside the request trace`() {
        settings.evidence.put(EVIDENCE_KEY, EVIDENCE_BYTES, LocalDate.now().plusYears(1))
        val (caseId, instrumentId) = newCase()
        val proposed = effects.propose(
            MAKER_ACTOR,
            ProposeRestriction(
                caseId,
                instrumentId,
                null,
                0,
                EffectScope(EffectScopeType.ACCOUNT, Ids.randomId(), null),
                RestrictionDisposition.HOLD,
                EffectExtent.Full,
            ),
        )

        Given {
            contentType("application/json")
            body("""{"revision":1,"contentSha256":"${proposed.revisions.single().contentSha256}"}""")
        } When {
            post("/api/v1/legal-cases/$caseId/restrictions/${proposed.restrictionId}/confirmation")
        } Then {
            statusCode(200)
        }

        exporter.contract()
            .requiresSpan("POST /api/v1/legal-cases/{caseId}/restrictions/{restrictionId}/confirmation")
            .requiresAttribute(
                "POST /api/v1/legal-cases/{caseId}/restrictions/{restrictionId}/confirmation",
                "http.response.status_code",
            )
            .requiresAttribute("UPDATE $DB.legal_restriction_revision", "db.sql.table")
            .requiresAttribute("UPDATE $DB.legal_restriction", "db.sql.table")
            .requiresAttribute("INSERT $DB.legal_restriction_outbox", "db.sql.table")
            .requiresAttribute("INSERT $DB.legal_case_audit", "db.sql.table")
            .requiresSameTraceAs(
                "POST /api/v1/legal-cases/{caseId}/restrictions/{restrictionId}/confirmation",
                "UPDATE $DB.legal_restriction_revision",
                "UPDATE $DB.legal_restriction",
                "INSERT $DB.legal_restriction_outbox",
                "INSERT $DB.legal_case_audit",
            )
            .hasNoErrorSpan()
            .verifiedAs("legal-process-restriction-confirm")
    }

    private fun newCase(): Pair<UUID, UUID> {
        val snapshot = LegalInstrumentSnapshot(
            kind = LegalInstrumentKind.ENFORCEMENT,
            jurisdiction = "CZ",
            subjectPartyId = Ids.randomId(),
            issuedAt = Instant.parse("2026-12-01T08:00:00Z"),
            servedAt = Instant.parse("2026-12-02T09:00:00Z"),
            publishedAt = null,
            triggerAt = Instant.parse("2026-12-02T09:00:00Z"),
            knownAt = Instant.parse("2026-12-03T10:00:00Z"),
            authorityReference = "TRACE-2026-1",
            evidenceReference = EVIDENCE_KEY,
            evidenceDigest = sha256Hex(EVIDENCE_BYTES),
            packRevision = "cz-2026.1",
            reviewData = mapOf("authorityReference" to "TRACE-2026-1"),
        )
        val view = cases.create(MAKER_ACTOR, CreateLegalCase("TRACE-${Ids.randomId()}", false, snapshot))
        return view.caseId to view.instruments.single().instrumentId
    }

    private companion object {
        const val MAKER = "legal-maker"
        const val CHECKER = "legal-checker"
        const val EVIDENCE_KEY = "evidence/trace.zfo"

        /**
         * Single source of the fixture database name: the JDBC instrumentation derives span names
         * as `OPERATION <db>.<table>` (unlike the reactive clients' bare table names), so the
         * contract below anchors on this constant and the container is seeded with the same value.
         */
        const val DB_NAME = "openbank_legal_process_trace"
        const val DB = DB_NAME
        val EVIDENCE_BYTES = byteArrayOf(1, 2, 3)
        val MAKER_ACTOR = LegalCaseActor(MAKER, false, personSub = "subject-maker")
    }
}
