// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel

import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Real HTTP, real Postgres, real file and broker adapters: a running critical CVE with a public
 * record is triaged once; the second run reads the Postgres dedup and neither fetches nor
 * writes again, and the note is readable through the API.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(StubUpstreams::class)
class VulnIntelEndToEndIT {
    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `one running critical CVE is triaged once across runs`() {
        QuarkusMock.installMockForType(FakeGateway(), LlmGatewayPort::class.java)
        QuarkusMock.installMockForType(FixedPolicy(), DraftTicketPolicyPort::class.java)
        StubUpstreams.publish("CVE-2026-2000")
        StubUpstreams.records["https://api.osv.dev/v1/vulns/CVE-2026-2000"] =
            osvRecord("CVE-2026-2000", published = Instant.now().minusSeconds(86_400).toString())
        StubUpstreams.fetches.clear()

        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("relevant", equalTo(1)).body("notesRecorded", equalTo(1)).body("livenessEarned", equalTo(true))
        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("candidates", equalTo(0)).body("notesRecorded", equalTo(0))

        assertThat(StubUpstreams.fetches).containsExactly("https://api.osv.dev/v1/vulns/CVE-2026-2000")
        given().get("/api/v1/vuln-intel-watcher/findings").then().statusCode(200)
            .body("enabled", equalTo(true))
            .body("lastRun.outcome", equalTo("SUCCEEDED"))
            .body("lastRun.finishedAt", notNullValue())
            .body("findings.findAll { $NOTED }.size()", equalTo(1))
            .body("findings.find { $NOTED }.summary", equalTo("The advisory concerns a running package."))
            .body("findings.find { $NOTED }.affectedImages", equalTo(listOf("openbank-ledger")))
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a CVE unknown to OSV is recorded from the CVE Program`() {
        QuarkusMock.installMockForType(FakeGateway(), LlmGatewayPort::class.java)
        QuarkusMock.installMockForType(FixedPolicy(), DraftTicketPolicyPort::class.java)
        val program = "https://cveawg.mitre.org/api/cve/CVE-2025-3000"
        StubUpstreams.publish("CVE-2025-3000")
        StubUpstreams.records[program] = cveProgramRecord("CVE-2025-3000")
        StubUpstreams.fetches.clear()

        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200).body("notesRecorded", equalTo(1))

        assertThat(StubUpstreams.fetches).containsExactly("https://api.osv.dev/v1/vulns/CVE-2025-3000", program)
        given().get("/api/v1/vuln-intel-watcher/findings").then().statusCode(200)
            .body("findings.find { it.vulnId == 'CVE-2025-3000' }.advisoryUrl", equalTo(program))
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `which CVE runs where is refused to a role without the detail permission`() {
        given().get("/api/v1/vuln-intel-watcher/findings").then().statusCode(403)
    }

    private companion object {
        /** The tests share one database, so each looks only at its own CVE. */
        const val NOTED = "it.vulnId == 'CVE-2026-2000'"
    }
}
