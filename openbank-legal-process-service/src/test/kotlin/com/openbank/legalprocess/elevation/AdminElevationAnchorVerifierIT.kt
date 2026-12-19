// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.LegalInboxDatabase
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import javax.sql.DataSource

@QuarkusTest
@TestProfile(AdminElevationAnchorVerifierIT.Profile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationAnchorVerifierIT {
    internal class Profile : QuarkusTestProfile {
        override fun getEnabledAlternatives() = mutableSetOf(ControllableAnchorReader::class.java)
        override fun getConfigOverrides() = mapOf("legal.admin-elevation.verifier.every" to "24h")
    }

    @Alternative
    @ApplicationScoped
    internal class ControllableAnchorReader : AdminElevationAnchorReader {
        var head: AdminElevationAnchor? = null
        var failure: RuntimeException? = null

        override fun head(): AdminElevationAnchor? {
            failure?.let { throw it }
            return head
        }
    }

    @Inject internal lateinit var store: PostgresAdminElevationStore

    @Inject internal lateinit var verifier: AdminElevationAnchorVerifier

    @Inject internal lateinit var reader: ControllableAnchorReader

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var registry: MeterRegistry

    @BeforeEach
    fun reset() {
        reader.failure = null
        reader.head = null
        dataSource.connection.use { db ->
            db.createStatement().use {
                it.execute("ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER USER")
                it.execute("DELETE FROM legal_admin_elevation_anchor_outbox")
                it.execute("DELETE FROM legal_admin_elevation_log")
                it.execute("DELETE FROM legal_admin_elevation")
                it.execute("UPDATE legal_admin_elevation_chain_head SET last_seq = 0, last_hash = '${"0".repeat(64)}'")
                it.execute("ALTER TABLE legal_admin_elevation_log ENABLE TRIGGER USER")
            }
        }
    }

    @Test
    fun `the production verification path detects a missing external head and a privileged tail delete`() {
        store.request("verifier-subject", request(), requireApproval = false, ttl = Duration.ofMinutes(5))
        reader.head = committedOutboxHead()

        assertThat(verifier.verify()).isEqualTo(AdminElevationVerificationOutcome.HEALTHY)
        assertThat(gauge("healthy")).isEqualTo(1.0)
        assertThat(lag()).isEqualTo(0.0)

        reader.head = null
        assertThat(verifier.verify()).isEqualTo(AdminElevationVerificationOutcome.INTEGRITY_FAILURE)
        assertThat(gauge("integrity_failure")).isEqualTo(1.0)
        assertThat(lag()).isEqualTo(-1.0)

        reader.head = committedOutboxHead()
        deleteLatestLogRowAsPrivilegedUser()
        assertThat(verifier.verify()).isEqualTo(AdminElevationVerificationOutcome.INTEGRITY_FAILURE)
        assertThat(gauge("integrity_failure")).isEqualTo(1.0)
    }

    @Test
    fun `audit service outage is unavailable rather than integrity success`() {
        reader.failure = IllegalStateException("synthetic audit-service outage")

        assertThat(verifier.verify()).isEqualTo(AdminElevationVerificationOutcome.UNAVAILABLE)
        assertThat(gauge("unavailable")).isEqualTo(1.0)
        assertThat(gauge("healthy")).isEqualTo(0.0)
    }

    private fun request() = ElevationRequest.validate(
        "Verify the production external anchor path",
        "#18805",
        listOf("ROLE_LEGAL_OFFICER"),
        "READ",
    )

    private fun committedOutboxHead() = dataSource.connection.use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT seq, hash FROM legal_admin_elevation_anchor_outbox ORDER BY seq DESC LIMIT 1",
            ).use { rows ->
                check(rows.next())
                AdminElevationAnchor(rows.getLong("seq"), rows.getString("hash"))
            }
        }
    }

    private fun deleteLatestLogRowAsPrivilegedUser() {
        dataSource.connection.use { db ->
            db.createStatement().use { statement ->
                statement.execute("ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER USER")
                try {
                    statement.execute(
                        "DELETE FROM legal_admin_elevation_log WHERE seq = (SELECT max(seq) FROM legal_admin_elevation_log)",
                    )
                } finally {
                    statement.execute("ALTER TABLE legal_admin_elevation_log ENABLE TRIGGER USER")
                }
            }
        }
    }

    private fun gauge(outcome: String) = registry.get(VERIFICATION_STATUS)
        .tag("outcome", outcome).gauge().value()

    private fun lag() = registry.get(WATERMARK_LAG).gauge().value()

    private companion object {
        const val VERIFICATION_STATUS = "openbank.legal.admin.elevation.anchor.verification.status"
        const val WATERMARK_LAG = "openbank.legal.admin.elevation.anchor.watermark.lag.entries"
    }
}
