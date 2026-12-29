// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Real resource, participation lock, opt-in PostgreSQL verifier, immutable evidence and transactional outbox. */
@QuarkusTest
@TestProfile(AdjustedCloseHttpIT.Profile::class)
@TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
class AdjustedCloseHttpIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresTestResource::class.java,
                mapOf("db" to "ledger_adjusted_http_sandbox"),
            ),
            QuarkusTestProfile.TestResourceEntry(SyntheticTransferEvidenceIT.NoBrokerResource::class.java),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "false",
            "authz.enforce" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.ledger.sandbox-adjusted-close" to "true",
            "openbank.ledger.day-lock.mode" to "enforce",
            "openbank.ledger.close.participants-mode" to "enforce",
            "openbank.ledger.close.participants.interest.principal" to "worker",
            "openbank.ledger.close.participants.lending.principal" to "loans-svc",
        )
    }

    @Inject
    lateinit var db: DataSource

    private val date = LocalDate.of(2020, 3, 10)
    private val path = "/api/v1/ledger/accounting-days/$date"

    private fun submit(key: String = "adjusted-close:$date") = given()
        .contentType("application/json")
        .header("Idempotency-Key", key)
        .post("$path/adjusted-close")

    @Test
    fun `only a fully evidenced refusal can commit once through the operator route`() {
        seed()
        assertThat(submit("adjusted-close:${date.plusDays(1)}").statusCode).isEqualTo(400)
        assertThat(submit().statusCode).isEqualTo(409)
        assertSnapshot("CUTOFF", 0)
        installVerifier()
        assertThat(submit().statusCode).isEqualTo(409)
        reconcile()
        assertThat(submit().statusCode).isEqualTo(409)
        review()
        assertThat(given().contentType("application/json").post("$path/transitions/TIED_OUT").statusCode).isEqualTo(409)
        assertSnapshot("CUTOFF", 0)
        failAfterEvidence()
        assertSnapshot("CUTOFF", 0)
        race()
        assertSnapshot("ADJUSTED", 1)
        val replay = submit()
        assertThat(replay.statusCode).isEqualTo(200)
        assertThat(replay.jsonPath().getBoolean("adjusted")).isTrue()
        assertSnapshot("ADJUSTED", 1)
    }

    private fun seed() {
        db.connection.use { c ->
            check(c.catalog == "ledger_adjusted_http_sandbox")
            c.createStatement().use { sql ->
                sql.execute(script("fixture-roles.sql"))
                sql.execute(
                    """
                    BEGIN;
                    SET LOCAL fixture.start_day='$date';
                    SET LOCAL fixture.first_amount='70';
                    SET LOCAL fixture.later_amount='30';
                    SET LOCAL fixture.scenario='normal';
                    ${script("fixture.sql")}
                    UPDATE ledger_close_participation SET outcome='REFUSED',items_processed=4,exercised_jobs='{}',
                        reason='accrual: 2 posting(s) refused — ACCRUAL_INCOMPLETE: 0 failed, 2 unavailable, ' ||
                               '0 product-IR refused, listingFailed=false'
                    WHERE business_date='$date';
                    INSERT INTO ledger_close_participation
                        (id,business_date,participant,outcome,reported_by,reported_at,reason,source_run_id)
                    SELECT gen_random_uuid(),DATE '$date',name,result,actor,now()-interval '2 days',reason,
                           encode(digest(name,'sha256'),'hex')
                    FROM (VALUES
                        ('lending','REFUSED','loans-svc','Lending due job has not completed'),
                        ('treasury','RAN','service-account-openbank-treasury',NULL),
                        ('billing','RAN','service-account-openbank-billing',NULL)
                    ) p(name,result,actor,reason);
                    COMMIT;
                    """.trimIndent(),
                )
            }
        }
    }

    private fun script(file: String) = checkNotNull(javaClass.getResource("/adjusted-close/$file")).readText()

    private fun installVerifier() {
        db.connection.use { connection ->
            connection.createStatement().use { sql ->
                sql.execute("SET ROLE fixture_close_owner")
                try {
                    sql.execute(script("install.sql"))
                } finally {
                    sql.execute("RESET ROLE")
                }
            }
        }
    }

    // Source custodians receive a report and digest, not permission to read the Ledger tables.
    private fun receipt(service: String): String = db.connection.use { c ->
        c.prepareStatement(
            "select id,source_run_id from ledger_close_participation where business_date=? and participant=?",
        ).use { stmt ->
            stmt.setObject(1, date)
            stmt.setString(2, service)
            stmt.executeQuery().use {
                check(it.next())
                val id = it.getObject(1, UUID::class.java)
                val run = it.getString(2)
                check(run.matches(Regex("[a-f0-9]{64}")))
                "'$id','$run'"
            }
        }
    }

    private fun reconcile() = execute(
        """
        SET SESSION AUTHORIZATION interest_owner;
        SELECT sandbox_close.reconcile('$date','interest',${receipt("interest")},
            repeat('a',64),repeat('b',64),6,6,2,1.25,1.25,0);
        RESET SESSION AUTHORIZATION;
        SET SESSION AUTHORIZATION lending_owner;
        SELECT sandbox_close.reconcile('$date','lending',${receipt("lending")},
            repeat('c',64),repeat('d',64),5,5,5,90,90,0);
        RESET SESSION AUTHORIZATION;
        """.trimIndent(),
    )

    private fun review() = execute(
        """
        SET SESSION AUTHORIZATION reviewer_a;
        SELECT sandbox_close.review('$date','accounting',sandbox_close.proof('$date'));
        RESET SESSION AUTHORIZATION;
        SET SESSION AUTHORIZATION reviewer_b;
        SELECT sandbox_close.review('$date','risk',sandbox_close.proof('$date'));
        RESET SESSION AUTHORIZATION;
        """.trimIndent(),
    )

    private fun execute(sql: String) {
        db.connection.use { c ->
            c.createStatement().use { it.execute(sql) }
        }
    }

    private fun failAfterEvidence() {
        execute(
            """
            CREATE FUNCTION refuse_adjusted_outbox() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF EXISTS (SELECT FROM sandbox_close.evidence WHERE business_date = '$date') THEN
                    RAISE EXCEPTION 'fixture refused outbox after evidence insertion';
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER reject_adjusted_event BEFORE INSERT ON ledger_outbox
                FOR EACH ROW EXECUTE FUNCTION refuse_adjusted_outbox();
            """.trimIndent(),
        )
        try {
            assertThat(submit().statusCode).isBetween(500, 599)
        } finally {
            execute("DROP TRIGGER reject_adjusted_event ON ledger_outbox")
        }
    }

    private fun race() {
        val workers = Executors.newFixedThreadPool(2)
        try {
            val contenders = db.connection.use { holder ->
                holder.autoCommit = false
                val pid = holdDay(holder)
                try {
                    List(2) { workers.submit<Int> { submit().statusCode } }.also { waitForBothReads(pid) }
                } finally {
                    holder.rollback()
                }
            }
            assertThat(contenders.map { it.get(30, TimeUnit.SECONDS) }).containsExactlyInAnyOrder(200, 409)
        } finally {
            workers.shutdownNow()
        }
    }

    private fun holdDay(holder: Connection): Int = holder.createStatement().use { statement ->
        statement.executeQuery(
            "select pg_backend_pid() from ledger_accounting_day where business_date='$date' for update",
        ).use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }

    private fun waitForBothReads(pid: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos()
        // The first operator queues on the row, the second on the participant fence.
        while (System.nanoTime() < deadline) {
            if (bothWaiting(pid)) return
            Thread.sleep(25)
        }
        error("Both HTTP requests must acquire the old version before releasing the fixture lock")
    }

    private fun bothWaiting(pid: Int): Boolean = db.connection.use { observer ->
        observer.prepareStatement(
            "with recursive waiting(pid) as (select ?::int union " +
                "select a.pid from pg_stat_activity a join waiting w on w.pid = any(pg_blocking_pids(a.pid)) " +
                "where a.datname=current_database() and a.wait_event_type='Lock') select count(*) from waiting",
        ).use { q ->
            q.setInt(1, pid)
            q.executeQuery().use { it.next() && it.getInt(1) >= 3 }
        }
    }

    private fun assertSnapshot(expected: String, version: Int) {
        db.connection.use { c ->
            c.createStatement().use { sql ->
                val installed = sql.executeQuery("select to_regnamespace('sandbox_close') is not null").use {
                    it.next() && it.getBoolean(1)
                }
                val evidence = if (installed) "(select count(*) from sandbox_close.evidence)" else "0"
                sql.executeQuery(
                    """
                    select status,version,$evidence,
                        (select count(*) from ledger_outbox where aggregate_id=d.id),
                        (select count(*) from ledger_close_participation where business_date='$date' and outcome='REFUSED')
                    from ledger_accounting_day d where business_date='$date'
                    """.trimIndent(),
                ).use {
                    check(it.next())
                    assertThat(it.getString(1)).isEqualTo(expected)
                    assertThat(it.getInt(2)).isEqualTo(version)
                    assertThat(it.getInt(3)).isEqualTo(version)
                    assertThat(it.getInt(4)).isEqualTo(version)
                    assertThat(it.getInt(5)).isEqualTo(2)
                }
            }
        }
    }
}
