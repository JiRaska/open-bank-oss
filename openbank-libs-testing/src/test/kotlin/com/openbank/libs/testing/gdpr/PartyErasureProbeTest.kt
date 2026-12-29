// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.gdpr

import com.openbank.libs.testing.containers.PostgresTestResource
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.ds.PGSimpleDataSource
import java.sql.Connection
import java.util.UUID

/** The probe has to notice a write that does not wait for an erasure; otherwise it proves nothing in a service. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PartyErasureProbeTest {
    private val resource = PostgresTestResource()
    private val dataSource = PGSimpleDataSource()
    private val probe = PartyErasureProbe(mockk(), dataSource)
    private val party = UUID.randomUUID()

    @BeforeAll
    fun start() {
        resource.init(mapOf("db" to "openbank_erasure_probe_selftest_it"))
        val config = resource.start()
        dataSource.setURL(config.getValue("quarkus.datasource.jdbc.url"))
        dataSource.user = config.getValue("quarkus.datasource.username")
        dataSource.password = config.getValue("quarkus.datasource.password")
        probe.update("CREATE TABLE erased_parties (party_id uuid PRIMARY KEY, erased_at timestamptz NOT NULL)")
        probe.update("CREATE TABLE notes (party_id uuid PRIMARY KEY, note text)")
    }

    @AfterAll
    fun stop() = resource.stop()

    @Test
    fun `a write that takes the lock waits and then sees the marker`() {
        var markers = -1L
        probe.writeDuringErasure(party) {
            inTransaction { connection ->
                connection.prepareStatement(
                    "SELECT pg_advisory_xact_lock_shared(hashtextextended('party-erasure:' || ?, 0))",
                ).use {
                    it.setString(1, party.toString())
                    it.executeQuery()
                }
                markers = probe.count("erased_parties WHERE party_id = ?", party)
            }
        }
        assertThat(markers).isEqualTo(1)
    }

    @Test
    fun `a write that takes no lock is reported`() {
        assertThatThrownBy {
            probe.writeDuringErasure(UUID.randomUUID()) { probe.count("notes") }
        }.hasMessageContaining("did not wait")
    }

    @Test
    fun `a change of the same row waits for the other transaction`() {
        val id = UUID.randomUUID()
        probe.update("INSERT INTO notes (party_id, note) VALUES (?, 'a')", id)

        probe.whileChanging("UPDATE notes SET note = 'b' WHERE party_id = ?", id) {
            probe.update("UPDATE notes SET note = note || 'c' WHERE party_id = ?", id)
        }

        assertThat(probe.count("notes WHERE party_id = ? AND note = 'bc'", id)).isEqualTo(1)
    }

    private fun inTransaction(work: (Connection) -> Unit) = dataSource.connection.use {
        it.autoCommit = false
        work(it)
        it.commit()
    }
}
