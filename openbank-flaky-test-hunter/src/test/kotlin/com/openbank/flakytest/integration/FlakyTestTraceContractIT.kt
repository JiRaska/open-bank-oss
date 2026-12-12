// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.flakytest.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.trace.RecordingSpanExporter
import com.openbank.libs.testing.trace.TraceContractProfile
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The observable distributed shape of the evidence-analysis write below.
 *
 * `POST /api/v1/flaky-test-hunter/evidence/analyze` turns an Admin UI Test Intelligence snapshot
 * into durable findings: a component with no execution-kind evidence yields a
 * MISSING_EXECUTION_EVIDENCE finding that [com.openbank.flakytest.application.usecase.FlakyTestHunterService]
 * diagnoses and persists in the `findings` table (ADR-0168 — the row the human approval workflow
 * and the audit trail read from, surviving a pod restart by design). The spans asserted here are
 * the service's OWN — Quarkus' OpenTelemetry auto-instrumentation produces them for the real HTTP
 * request and the real Postgres INSERT; `TraceContractRecorder` only adds an in-memory
 * `SpanProcessor` so a contract can read what an OTLP collector would receive. Nothing asserted
 * here is created by the test, so every assertion can fail.
 *
 * `requiresSameTrace` is the load-bearing one: it says the INSERT that actually persisted the
 * finding happened *inside* the request's trace. A write that escaped the request context — an
 * un-propagated reactive hop, a fire-and-forget executor — still writes the row and still
 * answers 200, is invisible to every persistence assertion this module already had, and lands in
 * a trace of its own. For a finding that is the input to a four-eyes approval, an unattributable
 * row is not a cosmetic gap: the approver cannot tie the diagnosis back to the request that filed
 * it. The LLM diagnosis in this test degrades deterministically (no model api-key is seeded, so
 * [com.openbank.libs.llm.OpenAiCompatibleLlmGatewayClient] answers null without any egress call)
 * — the INSERT under contract is real.
 *
 * This module had zero trace evidence before this test (the evidence matrix lists trace as a
 * gap); the evidence-analysis persist is the service's most important write, so it is the right
 * first contract here.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(FlakyTestTraceContractIT.FlakyTestTraceProfile::class)
class FlakyTestTraceContractIT {

    /** The libs baseline gives this class its own boot (own recorder, dispatcher off). */
    class FlakyTestTraceProfile : TraceContractProfile() {
        override fun extraConfigOverrides(): Map<String, String> = mapOf(
            // Pin the sampler: this module pins `parentbased_traceidratio` with arg 0.1 in
            // application.yaml (#17914), and with a ratio sampler the contract becomes a function
            // of a sampling decision the test does not control — 90% of spans legitimately never
            // exist (observed fleet-side as flaky 'observed span names only: []'). The contract
            // asserts span presence and context flow, not sampling policy.
            "quarkus.otel.traces.sampler" to "always_on",
        )
    }

    @Inject
    lateinit var exporter: RecordingSpanExporter

    @Test
    @TestSecurity(user = "trace-it", roles = ["ROLE_ADMIN"])
    fun `analyzing evidence keeps the request and its finding INSERT in one trace`() {
        // A fresh snapshotId per run: the finding id is derived from it, and a leftover row from
        // an earlier boot would short-circuit the persist this contract exists to observe.
        val snapshotId = "trace-${UUID.randomUUID()}"

        Given {
            contentType("application/json")
            body(
                """
                {
                  "snapshotId": "$snapshotId",
                  "collectedAt": "2026-12-10T12:00:00Z",
                  "components": [
                    {
                      "component": "openbank-ledger-service",
                      "moneyPath": false,
                      "evidence": [{"kind": "trace", "state": "passed"}],
                      "declaredInfrastructure": [],
                      "observedInfrastructureStarts": 0
                    }
                  ]
                }
                """.trimIndent(),
            )
        } When {
            post("/api/v1/flaky-test-hunter/evidence/analyze")
        } Then {
            statusCode(200)
            // Exactly one finding: 'trace' is not an execution kind, so the component carries a
            // MISSING_EXECUTION_EVIDENCE finding, diagnosed and persisted before the response.
            body("$", hasSize<Any>(1))
        }

        exporter.contract()
            .requiresSpan("POST /api/v1/flaky-test-hunter/evidence/analyze")
            .requiresAttribute("POST /api/v1/flaky-test-hunter/evidence/analyze", "http.response.status_code")
            .requiresAttribute("INSERT findings", "db.sql.table")
            .requiresSameTrace("POST /api/v1/flaky-test-hunter/evidence/analyze", "INSERT findings")
            .hasNoErrorSpan()
            .verifiedAs("flakytest-evidence-finding-persist")
    }
}
