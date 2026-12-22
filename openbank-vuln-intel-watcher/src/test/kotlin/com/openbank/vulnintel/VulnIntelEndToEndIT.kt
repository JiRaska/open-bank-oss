// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel

import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import com.openbank.vulnintel.application.port.TriageIssuePort
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Real HTTP, real Postgres, real Prometheus/broker adapters: a running critical CVE with a fresh
 * OSV record is triaged once; the second run reads the Postgres dedup and neither fetches nor
 * writes again.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(StubUpstreams::class)
class VulnIntelEndToEndIT {
    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `one running critical CVE is triaged once across runs`() {
        val issues = RecordingIssues()
        QuarkusMock.installMockForType(FakeGateway(), LlmGatewayPort::class.java)
        QuarkusMock.installMockForType(issues, TriageIssuePort::class.java)
        QuarkusMock.installMockForType(FixedPolicy(), DraftTicketPolicyPort::class.java)
        StubUpstreams.prometheusUp = true
        StubUpstreams.series.clear()
        StubUpstreams.series.add(StubUpstreams.series("CVE-2026-2000"))
        StubUpstreams.records["https://api.osv.dev/v1/vulns/CVE-2026-2000"] =
            osvRecord("CVE-2026-2000", published = Instant.now().minusSeconds(86_400).toString())
        StubUpstreams.fetches.clear()

        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("relevant", equalTo(1)).body("issuesFiled", equalTo(1)).body("livenessEarned", equalTo(true))
        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("candidates", equalTo(0)).body("issuesFiled", equalTo(0))

        assertThat(StubUpstreams.fetches).containsExactly("https://api.osv.dev/v1/vulns/CVE-2026-2000")
        assertThat(issues.calls).hasSize(1)
        assertThat(issues.calls.single().note).isNotNull
    }
}
