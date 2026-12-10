// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.openbank.analytics.infrastructure.support.KGenericContainer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * ADR-0384 D3 marts against a REAL ClickHouse: every `clickhouse/V*.sql` resource applied in version
 * order (so V18 is proven against the schema it actually lands on, not a hand-made fixture), then
 * fixtures, then the gold answers.
 *
 * What each test is FOR — the sabotage that must turn it red:
 *  - drop `synthetic = 0` from a gold view -> the canary client appears and `synthetic is excluded` fails;
 *  - drop a 90-day TTL -> `per-party objects carry the 90-day TTL` fails;
 *  - swap `uniqExact(event_id)` for `count()` -> the redelivered duplicate doubles `calls`.
 *
 * Image: the fleet pin (26.8-alpine, as ClickHouseAnalyticsSinkIT) unless `OB_IT_CLICKHOUSE_IMAGE`
 * names a locally cached one.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpWarehouseIT {

    companion object {
        private const val BRONZE_INSERT =
            "INSERT INTO openbank_analytics.bronze_events (event_id,aggregate_type,aggregate_id,aggregate_version," +
                "event_type,occurred_at,source_service,schema_version,synthetic,payload) FORMAT JSONEachRow\n"

        @Container
        @JvmStatic
        private val clickhouse: KGenericContainer =
            KGenericContainer(System.getenv("OB_IT_CLICKHOUSE_IMAGE") ?: "clickhouse/clickhouse-server:26.8-alpine")
                .withEnv("CLICKHOUSE_SKIP_USER_SETUP", "1")
                .withExposedPorts(8123)
                .waitingFor(Wait.forHttp("/ping").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(5)))
    }

    private val http = HttpClient.newHttpClient()

    private fun q(sql: String): String {
        val req = HttpRequest.newBuilder(URI.create("http://${clickhouse.host}:${clickhouse.getMappedPort(8123)}/"))
            .POST(HttpRequest.BodyPublishers.ofString(sql)).build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        check(res.statusCode() in 200..299) { "ClickHouse ${res.statusCode()}: ${res.body().take(400)}\n$sql" }
        return res.body().trim()
    }

    @BeforeAll
    fun schemaAndFixtures() {
        val dir = Path.of("src/main/resources/clickhouse")
        Files.list(dir).use { s -> s.filter { it.fileName.toString().matches(Regex("V\\d+__.*\\.sql")) }.toList() }
            .sortedBy { it.fileName.toString().substringAfter('V').substringBefore("__").toInt() }
            .forEach { f ->
                Files.readString(f).replace(Regex("--[^\n]*"), "")
                    .split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach(::q)
            }
        toolCallFixtures()
        bronzeFixtures()
        connectionFixtures()
    }

    private fun toolCallFixtures() {
        q(
            "INSERT INTO openbank_analytics.silver_mcp_tool_calls FORMAT JSONEachRow\n" + listOf(
                toolCall(1, "acme", "aa", "allow", "success", "none", "none", 100, 0),
                toolCall(2, "acme", "aa", "deny", "denied", "policy", "refused", 5, 0),
                // At-least-once redelivery of event 1: must not double any count.
                toolCall(1, "acme", "aa", "allow", "success", "none", "none", 100, 0),
                // The synthetic canary: visible in silver, absent from every gold view.
                toolCall(3, "canary", "ss", "allow", "success", "none", "none", 5, 1),
                // An erased party's later call: counted, linked to nobody.
                toolCall(4, "acme", null, "allow", "success", "none", "none", 7, 0),
            ).joinToString("\n"),
        )
    }

    private fun bronzeFixtures() {
        q(
            BRONZE_INSERT +
                listOf(
                    bronze(
                        11,
                        "PAYMENTPROPOSAL",
                        "p1",
                        "PaymentProposalCreated",
                        "2026-12-01 10:00:00.000",
                        """{"status":"PENDING","revision":1,"mcpClientId":"acme","partyRef":"aa"}""",
                    ),
                    bronze(
                        12,
                        "PAYMENTPROPOSAL",
                        "p1",
                        "PaymentProposalApproved",
                        "2026-12-01 10:00:30.000",
                        """{"status":"APPROVED","revision":2,"mcpClientId":"acme","partyRef":"aa"}""",
                    ),
                    bronze(
                        13,
                        "PAYMENTPROPOSAL",
                        "p2",
                        "PaymentProposalCreated",
                        "2026-12-01 11:00:00.000",
                        """{"status":"PENDING","revision":1,"mcpClientId":"acme","partyRef":"aa"}""",
                    ),
                    bronze(
                        14,
                        "PAYMENTPROPOSAL",
                        "p2",
                        "PaymentProposalRejected",
                        "2026-12-01 11:01:30.000",
                        """{"status":"REJECTED","revision":2,"mcpClientId":"acme","partyRef":"aa"}""",
                    ),
                    bronze(
                        15,
                        "PAYMENTPROPOSAL",
                        "p3",
                        "PaymentProposalCreated",
                        "2026-12-01 12:00:00.000",
                        """{"status":"PENDING","revision":1,"mcpClientId":"canary","partyRef":"ss"}""",
                        synthetic = 1,
                    ),
                ).joinToString("\n"),
        )
    }

    private fun connectionFixtures() {
        q(
            BRONZE_INSERT +
                listOf(
                    bronze(
                        21,
                        "MCP_CONNECTION",
                        "g1",
                        "McpClientGrantActivated",
                        "2026-11-30 09:00:00.000",
                        """{"clientId":"acme","partyRef":"aa","jktRef":"j1"}""",
                    ),
                    bronze(
                        22,
                        "MCP_CONNECTION",
                        "g1",
                        "McpClientGrantRevoked",
                        "2026-12-02 09:00:00.000",
                        """{"clientId":"acme","partyRef":"aa","reasonCode":"customer","jktRef":"j1"}""",
                    ),
                    bronze(
                        23,
                        "MCP_CONNECTION",
                        "g2",
                        "McpClientGrantActivated",
                        "2026-11-30 09:05:00.000",
                        """{"clientId":"acme","partyRef":"bb","jktRef":"j1"}""",
                    ),
                ).joinToString("\n"),
        )
    }

    @Suppress("LongParameterList")
    private fun toolCall(
        n: Int,
        client: String,
        ref: String?,
        decision: String,
        outcome: String,
        layer: String,
        reason: String,
        latency: Int,
        synthetic: Int,
    ) = """{"event_id":"00000000-0000-0000-0000-00000000000$n","occurred_at":"2026-12-01 10:0$n:00.000",""" +
        """"ingested_at":"2026-12-01 10:0$n:01.000","client_id":"$client","party_ref":${ref?.let {
            "\"$it\""
        } ?: "null"},""" +
        """"tool":"accounts.list","capability":"read","decision":"$decision","outcome":"$outcome",""" +
        """"reject_layer":"$layer","reject_reason":"$reason","latency_ms":$latency,"response_bytes":10,""" +
        """"synthetic":$synthetic,"schema_version":1}"""

    @Suppress("LongParameterList")
    private fun bronze(
        n: Int,
        type: String,
        id: String,
        eventType: String,
        at: String,
        payload: String,
        synthetic: Int = 0,
    ) = """{"event_id":"10000000-0000-0000-0000-0000000000$n","aggregate_type":"$type","aggregate_id":"$id",""" +
        """"aggregate_version":$n,"event_type":"$eventType","occurred_at":"$at",""" +
        """"source_service":"delegation-service",""" +
        """"schema_version":1,"synthetic":$synthetic,"payload":${"\"" + payload.replace("\"", "\\\"") + "\""}}"""

    @Test
    fun `daily channel activity counts each event once and excludes the synthetic canary`() {
        assertThat(
            q(
                "SELECT calls, denied, active_parties, p95_latency_ms FROM openbank_analytics.gold_mcp_channel_daily WHERE client_id = 'acme' FORMAT TSV",
            ),
        )
            .isEqualTo("3\t1\t1\t100")
    }

    @Test
    fun `synthetic is visible in silver and excluded from every gold view`() {
        assertThat(
            q("SELECT count() FROM openbank_analytics.silver_mcp_tool_calls WHERE synthetic = 1 FORMAT TSV"),
        ).isEqualTo("1")
        listOf(
            "gold_mcp_channel_daily",
            "gold_mcp_reject_mix_daily",
            "gold_mcp_client_scorecard",
            "gold_mcp_proposal_funnel",
            "gold_mcp_abuse_indicators",
        ).forEach { v ->
            assertThat(
                q("SELECT count() FROM openbank_analytics.$v WHERE client_id = 'canary' FORMAT TSV"),
            ).describedAs(v).isEqualTo("0")
        }
    }

    @Test
    fun `deny mix is derived from outcome and reason`() {
        assertThat(
            q(
                "SELECT reject_layer, reject_reason, rejects FROM openbank_analytics.gold_mcp_reject_mix_daily FORMAT TSV",
            ),
        )
            .isEqualTo("policy\trefused\t1")
    }

    @Test
    fun `proposal funnel counts stages and time-to-decision`() {
        assertThat(
            q(
                "SELECT created, decided, approved, rejected, p50_decision_seconds FROM openbank_analytics.gold_mcp_proposal_funnel WHERE client_id = 'acme' FORMAT TSV",
            ),
        )
            // quantileExact over the two decision times {30 s, 90 s} returns the upper one.
            .isEqualTo("2\t2\t1\t1\t90")
    }

    @Test
    fun `connection cohorts split retained from revoked with the reason code`() {
        assertThat(
            q(
                "SELECT end_state, reason_code, connections FROM openbank_analytics.gold_mcp_connection_cohorts ORDER BY end_state FORMAT TSV",
            ),
        )
            .isEqualTo("active\tnone\t1\nrevoked\tcustomer\t1")
    }

    @Test
    fun `abuse indicators measure bursts per pseudonym and never key a null ref`() {
        assertThat(
            q(
                "SELECT indicator, uniqExact(event_id) AS value FROM openbank_analytics.gold_mcp_abuse_indicators " +
                    "WHERE party_ref = 'aa' GROUP BY indicator ORDER BY indicator FORMAT TSV",
            ),
        )
            .isEqualTo("calls_per_party\t2\ndenies_per_party\t1\nproposals_created_per_party\t2")
        assertThat(
            q("SELECT count() FROM openbank_analytics.gold_mcp_abuse_indicators WHERE party_ref = '' FORMAT TSV"),
        ).isEqualTo("0")
        assertThat(
            q("SELECT distinct_parties FROM openbank_analytics.gold_mcp_key_reuse WHERE jkt_ref = 'j1' FORMAT TSV"),
        ).isEqualTo("2")
        assertThat(q("SELECT new_grants FROM openbank_analytics.gold_mcp_grant_bursts FORMAT TSV")).isEqualTo("2")
    }

    @Test
    fun `per-party objects carry the 90-day TTL and the tombstone carries none`() {
        listOf("silver_mcp_tool_calls", "gold_mcp_abuse_indicators").forEach { t ->
            assertThat(
                q(
                    "SELECT engine_full FROM system.tables WHERE database = 'openbank_analytics' AND name = '$t' FORMAT TSV",
                ),
            )
                .describedAs(t).contains("toIntervalDay(90)")
        }
        assertThat(
            q(
                "SELECT engine_full FROM system.tables WHERE database = 'openbank_analytics' AND name = 'erased_subjects' FORMAT TSV",
            ),
        )
            .doesNotContain("TTL")
    }

    @Test
    fun `merge physically expires 90-day party history but never the erasure tombstone`() {
        q(
            """
            INSERT INTO openbank_analytics.silver_mcp_tool_calls
                (event_id, occurred_at, ingested_at, client_id, party_ref, tool, capability,
                 decision, outcome, reject_layer, reject_reason, latency_ms, response_bytes, synthetic, schema_version)
            VALUES
                ('00000000-0000-0000-0000-000000000005', '2020-01-01 00:00:00.000', '2020-01-01 00:00:01.000',
                 'expired', 'old-party', 'accounts.list', 'read', 'allow', 'success', 'none', 'none', 1, 1, 0, 1)
            """.trimIndent(),
        )
        q(
            """
            INSERT INTO openbank_analytics.erased_subjects (aggregate_type, subject_id, erased_at)
            VALUES ('MCP_PARTY', '00000000-0000-0000-0000-000000000099', '2020-01-01 00:00:00.000')
            """.trimIndent(),
        )

        q("OPTIMIZE TABLE openbank_analytics.silver_mcp_tool_calls FINAL")
        q("OPTIMIZE TABLE openbank_analytics.gold_mcp_abuse_indicators FINAL")
        q("OPTIMIZE TABLE openbank_analytics.erased_subjects FINAL")

        listOf("silver_mcp_tool_calls", "gold_mcp_abuse_indicators").forEach { table ->
            assertThat(
                q(
                    "SELECT count() FROM openbank_analytics.$table " +
                        "WHERE event_id = toUUID('00000000-0000-0000-0000-000000000005') FORMAT TSV",
                ),
            ).describedAs(table).isEqualTo("0")
        }
        assertThat(
            q(
                "SELECT count() FROM openbank_analytics.erased_subjects " +
                    "WHERE subject_id = '00000000-0000-0000-0000-000000000099' FORMAT TSV",
            ),
        ).isEqualTo("1")
    }

    @Test
    fun `no gold view exposes a party_ref column except the thresholded abuse table`() {
        val leaking = q(
            "SELECT table FROM system.columns WHERE database = 'openbank_analytics' AND table LIKE 'gold_mcp_%' " +
                "AND name = 'party_ref' AND table NOT LIKE 'gold_mcp_abuse_indicators%' FORMAT TSV",
        )
        assertThat(leaking).isEmpty()
    }
}
