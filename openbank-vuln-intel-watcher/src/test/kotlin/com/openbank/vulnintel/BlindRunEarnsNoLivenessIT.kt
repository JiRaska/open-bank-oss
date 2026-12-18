// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel

import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.vulnintel.application.port.DraftTicketPolicyPort
import com.openbank.vulnintel.application.port.TriageIssuePort
import com.openbank.vulnintel.infrastructure.schedule.VulnIntelRunner
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test

/**
 * A run that could not SEE the inventory must not record liveness success. Its own profile so the
 * application — and therefore the liveness gauge — is fresh: `success_recorded` must still be 0
 * after a completed run against a Prometheus answering 503, and after one against an empty inventory.
 *
 * Falsified by hand: making VulnIntelRunResult.livenessEarned return `skippedReason == null`
 * (dropping the blind clause) turns this test red.
 */
@QuarkusTest
@TestProfile(BlindRunEarnsNoLivenessIT.Blind::class)
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(StubUpstreams::class)
class BlindRunEarnsNoLivenessIT {
    class Blind : QuarkusTestProfile {
        override fun getConfigProfile() = "test"
    }

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a run against an unreachable or empty inventory files nothing and records no liveness`() {
        val issues = RecordingIssues()
        QuarkusMock.installMockForType(FakeGateway(), LlmGatewayPort::class.java)
        QuarkusMock.installMockForType(issues, TriageIssuePort::class.java)
        QuarkusMock.installMockForType(FixedPolicy(), DraftTicketPolicyPort::class.java)
        StubUpstreams.fetches.clear()

        StubUpstreams.prometheusUp = false
        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("blindReason", notNullValue()).body("livenessEarned", equalTo(false))

        StubUpstreams.prometheusUp = true
        StubUpstreams.series.clear()
        given().post("/api/v1/vuln-intel-watcher/run").then().statusCode(200)
            .body("blindReason", notNullValue()).body("livenessEarned", equalTo(false))

        assertThat(issues.calls).isEmpty()
        assertThat(StubUpstreams.fetches).isEmpty()
        val gauge = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, VulnIntelRunner.WORKFLOW).gauge()
        assertThat(gauge).isNotNull
        assertThat(gauge!!.value()).isEqualTo(0.0)
    }
}
