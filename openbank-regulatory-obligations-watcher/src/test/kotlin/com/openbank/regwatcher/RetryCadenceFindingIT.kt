// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.regwatcher

import com.openbank.libs.llm.LlmGatewayPort
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.regwatcher.application.port.DraftTicketPolicyPort
import com.openbank.regwatcher.application.port.GovernanceIssuePort
import com.openbank.regwatcher.application.port.IssueResult
import com.openbank.regwatcher.domain.FindingDisposition
import com.openbank.regwatcher.domain.FindingKind
import com.openbank.regwatcher.domain.WatchFinding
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** A retryable cadence outcome must not suppress assessment of the same content on the next run. */
@QuarkusTest
@TestProfile(RetryCadenceFindingIT.RetryProfile::class)
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(StubBroker::class)
class RetryCadenceFindingIT {
    class RetryProfile : QuarkusTestProfile {
        override fun getConfigProfile() = "test"

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.regulatory-watcher.register.resource" to "test-register/cadence-retry.yaml",
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    private val model = FakeModel()
    private val issues = RecordingIssues()

    @BeforeEach
    fun install() {
        QuarkusMock.installMockForType(model, LlmGatewayPort::class.java)
        QuarkusMock.installMockForType(issues, GovernanceIssuePort::class.java)
        QuarkusMock.installMockForType(AllowPolicy(), DraftTicketPolicyPort::class.java)
        StubBroker.pages.clear()
        StubBroker.calls.clear()
        clearTargetState()
    }

    @AfterEach
    fun cleanUp() {
        clearTargetState()
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `writer unavailable is retried against unchanged content`() {
        val sha = "d".repeat(64)
        val fingerprint = fingerprint(sha)
        StubBroker.pages[SPEC] = StubBroker.Page("FETCHED", sha, "Hlášení se předává měsíčně do 15. dne.")
        issues.nextResult = IssueResult.NotFiled("writer outage")

        trigger().body("issuesFiled", equalTo(0)).body("deferred", equalTo(1))
        assertThat(model.prompts).hasSize(1)
        assertThat(issues.calls).hasSize(1)
        assertThat(dispositions(fingerprint)).containsExactly(FindingDisposition.NOT_FILED_WRITER_UNAVAILABLE.name)

        trigger().body("issuesFiled", equalTo(1)).body("deferred", equalTo(0))
        assertThat(model.prompts).hasSize(2)
        assertThat(issues.calls).hasSize(2)
        assertThat(issues.filed).singleElement().satisfies({
            assertThat(it.kind).isEqualTo(FindingKind.CADENCE_CONFIRMATION)
            assertThat(it.sha256).isEqualTo(sha)
        })
        assertThat(dispositions(fingerprint)).containsExactly(
            FindingDisposition.NOT_FILED_WRITER_UNAVAILABLE.name,
            FindingDisposition.FILED.name,
        )
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `deferred finding is retried against unchanged content`() {
        val sha = "e".repeat(64)
        val fingerprint = fingerprint(sha)
        StubBroker.pages[SPEC] = StubBroker.Page("FETCHED", sha, "Hlášení se předává měsíčně do 15. dne.")
        seedDeferredFinding(fingerprint, sha)

        trigger().body("issuesFiled", equalTo(1)).body("deferred", equalTo(0))
        assertThat(model.prompts).hasSize(1)
        assertThat(issues.calls).hasSize(1)
        assertThat(issues.filed).singleElement().satisfies({
            assertThat(it.kind).isEqualTo(FindingKind.CADENCE_CONFIRMATION)
            assertThat(it.sha256).isEqualTo(sha)
        })
        assertThat(dispositions(fingerprint)).containsExactly(
            FindingDisposition.DEFERRED.name,
            FindingDisposition.FILED.name,
        )
    }

    private fun trigger() = given().post("/api/v1/regulatory-watcher/run").then().statusCode(200)

    private fun fingerprint(sha: String): String = WatchFinding.fingerprintOf(
        FindingKind.CADENCE_CONFIRMATION,
        SPEC,
        sha,
        listOf("test-cadence-retry-row"),
    )

    private fun clearTargetState() {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM watch_findings WHERE source_url = ?").use { statement ->
                statement.setString(1, SPEC)
                statement.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM source_baselines WHERE url = ?").use { statement ->
                statement.setString(1, SPEC)
                statement.executeUpdate()
            }
        }
    }

    private fun seedDeferredFinding(fingerprint: String, sha: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO watch_findings (
                    id, fingerprint, kind, verdict, disposition, obligation_id, source_url, sha256,
                    source_quote, summary, tool_calls, policy_decision, recorded_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setString(2, fingerprint)
                statement.setString(3, FindingKind.CADENCE_CONFIRMATION.name)
                statement.setString(4, "SUPPORTS")
                statement.setString(5, FindingDisposition.DEFERRED.name)
                statement.setString(6, "test-cadence-retry-row")
                statement.setString(7, SPEC)
                statement.setString(8, sha)
                statement.setString(9, "Hlášení se předává měsíčně do 15. dne.")
                statement.setString(10, "Deferred by an earlier run")
                statement.setString(11, "web.fetch")
                statement.setString(12, "not evaluated")
                statement.setObject(13, OffsetDateTime.now(ZoneOffset.UTC))
                statement.executeUpdate()
            }
        }
    }

    private fun dispositions(fingerprint: String): List<String> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT disposition FROM watch_findings WHERE fingerprint = ? ORDER BY recorded_at, id",
        ).use { statement ->
            statement.setString(1, fingerprint)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }

    companion object {
        const val SPEC = WatchRunEndToEndIT.SPEC
    }
}
