// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.MigratedPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration

class AdminElevationStoreTest {
    private val request =
        ElevationRequest(
            "Repair a stuck legal case for issue triage",
            "OB-12",
            listOf("ROLE_LEGAL_APPROVER"),
            ElevationAccess.READ,
        )

    @Test
    fun `approval needs a different admin and only then starts the TTL`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        val pending = store.request("maker", request, requireApproval = true, ttl = Duration.ofMinutes(60))
        assertEquals(ElevationStatus.PENDING_APPROVAL, pending.status)
        assertNull(store.live("maker"), "pending grants nothing")
        assertThrows(ElevationConflictException::class.java) {
            store.approve(pending.id, "maker", Duration.ofMinutes(60))
        }
        val active = store.approve(pending.id, "checker", Duration.ofMinutes(60))
        assertEquals("checker", active.approvedBy)
        assertNotNull(store.live("maker"))
        store.end("maker")
    }

    @Test
    fun `the log is append-only and a tampered row breaks the chain`() {
        val store = PostgresAdminElevationStore(db.dataSource)
        store.request("tamper", request, requireApproval = false, ttl = Duration.ofMinutes(5))
        assertThrows(Exception::class.java) {
            db.dataSource.connection.use {
                it.createStatement().execute("UPDATE legal_admin_elevation_log SET reason = 'x'")
            }
        }
        assertThrows(Exception::class.java) {
            db.dataSource.connection.use { it.createStatement().execute("DELETE FROM legal_admin_elevation_log") }
        }
        // A superuser who disables the trigger and rewrites a row is still caught by the chain.
        db.dataSource.connection.use { c ->
            c.createStatement().use { st ->
                st.execute(
                    "ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER legal_admin_elevation_log_append_only",
                )
                st.execute(
                    "UPDATE legal_admin_elevation_log SET actor_subject = 'someone-else' WHERE seq = (SELECT min(seq) FROM legal_admin_elevation_log)",
                )
                st.execute("ALTER TABLE legal_admin_elevation_log ENABLE TRIGGER legal_admin_elevation_log_append_only")
            }
        }
        assertNotNull(store.verifyChain())
    }

    companion object {
        private val db = MigratedPostgres()

        @JvmStatic
        @AfterAll
        fun stop() = db.close()
    }
}
