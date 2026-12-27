// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.integration

import com.openbank.document.it.PostgresRedisTestResource
import com.openbank.libs.testing.gdpr.PartyErasureProbe
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/** In-memory delivery against PostgreSQL verifies scoped counts, isolation and replay. */
@QuarkusTest
@QuarkusTestResource(DocumentPartyBrowseBoundedIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class PartyErasureIT {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    @field:Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    private val probe by lazy { PartyErasureProbe(connector, dataSource) }

    @Test
    fun `an erasure reports what is kept and why, and a second delivery reports the same`() {
        val party = UUID.randomUUID()
        seed(party)
        seed(UUID.randomUUID())
        val before = held(party)

        assertThat(probe.erase(party)).isEqualTo(REPORT)
        assertThat(probe.erase(party)).isEqualTo(REPORT)

        assertThat(held(party)).isEqualTo(before)
    }

    @Test
    fun `a party without data here is answered too`() {
        assertThat(probe.erase(UUID.randomUUID())).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
    }

    @Test
    fun `a co-signer can request erasure independently and only exact signer references match`() {
        val owner = UUID.randomUUID()
        val second = UUID.randomUUID()
        val unrelated = UUID.randomUUID()
        val signers = """[{"partyRef":"$owner"},{"partyRef":"${second.toString().uppercase()}"}, """ +
            """{"partyRef":"prefix-$unrelated","note":"$unrelated"}]"""
        val document = document(owner, "COMPLETED", signers)
        val ceremony = mapOf("signature_ceremonies" to "RETAINED_PENDING_DECISION:1")

        val ownerReport = ceremony + ("documents (completed ceremony)" to "RETAINED_PENDING_DECISION:1")
        assertThat(probe.erase(owner)).isEqualTo(ownerReport)
        assertThat(probe.erase(second)).isEqualTo(ceremony)
        assertThat(probe.erase(second)).isEqualTo(ceremony)
        assertThat(probe.erase(unrelated)).isEqualTo(mapOf("all" to "NOTHING_HELD:0"))
        val evidence = "signature_ceremonies WHERE document_id = ? AND signers_json = ?"
        assertThat(probe.count(evidence, document, signers)).isEqualTo(1L)
        assertThat(probe.count("documents WHERE id = ? AND party_ref = ?", document, owner.toString())).isEqualTo(1L)
    }

    private fun held(partyId: UUID): List<Long> = HELD.map { probe.count(it, partyId) }

    private fun seed(partyId: UUID) {
        document(partyId, ceremony = "COMPLETED")
        document(partyId, ceremony = "PENDING")
        document(partyId, ceremony = null)
    }

    private fun document(partyId: UUID, ceremony: String?, signers: String = """[{"partyRef":"$partyId"}]"""): UUID {
        val document = UUID.randomUUID()
        probe.update(
            "INSERT INTO documents (id, template_code, template_version, sha256, storage_key, party_ref) " +
                "VALUES (?, 'erasure-it', '1', repeat('0', 64), ?, ?)",
            document,
            "erasure-it/$document",
            partyId.toString(),
        )
        if (ceremony != null) {
            probe.update(
                "INSERT INTO signature_ceremonies (id, document_id, signers_json, status) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(),
                document,
                signers,
                ceremony,
            )
        }
        return document
    }

    private companion object {
        val REPORT = mapOf(
            "documents (completed ceremony)" to "RETAINED_PENDING_DECISION:1",
            "documents (other)" to "RETAINED_PENDING_DECISION:2",
            "signature_ceremonies" to "RETAINED_PENDING_DECISION:2",
        )
        val HELD = listOf(
            "documents WHERE party_ref = CAST(? AS text)",
        )
    }
}
