// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.domain.model.DocumentScanStatus
import com.openbank.party.domain.model.DocumentType
import com.openbank.party.domain.model.PartyDocumentFile
import com.openbank.party.infrastructure.persistence.repository.PartyDocumentFileRepositoryImpl
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

@QuarkusTest
@TestProfile(PartyDocumentScanEvidenceIT.NoDispatchProfile::class)
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_it")],
)
class PartyDocumentScanEvidenceIT {
    class NoDispatchProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf("openbank.outbox.dispatch-enabled" to "false")
    }

    @Inject
    lateinit var repository: PartyDocumentFileRepositoryImpl

    private fun <T> onEventLoop(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    @Test
    fun `evidence for a disappeared document is rejected instead of silently succeeding`() {
        val missing = document().cleanCopy()

        assertThatThrownBy { onEventLoop { repository.updateScanEvidence(missing) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Document disappeared")
    }

    @Test
    fun `clean evidence is committed and read back from postgres`() {
        val pending = document()
        onEventLoop { repository.save(pending) }

        // The first-download path replaces the declared type with the detected one, so evidence carries it.
        onEventLoop { repository.updateScanEvidence(pending.cleanCopy().copy(mimeType = "image/png")) }
        val stored = onEventLoop { repository.findByIdAndPartyId(pending.id, pending.partyId) }

        assertThat(stored).isNotNull
        assertThat(stored!!.scanStatus).isEqualTo(DocumentScanStatus.CLEAN)
        assertThat(stored.contentSha256).isEqualTo(SHA256)
        assertThat(stored.scannedAt).isNotNull
        assertThat(stored.scanSignature).isEqualTo("OK")
        assertThat(stored.mimeType).isEqualTo("image/png")
    }

    @Test
    fun `evidence cannot cross party or content boundaries`() {
        val pending = document()
        onEventLoop { repository.save(pending) }

        assertThatThrownBy {
            onEventLoop { repository.updateScanEvidence(pending.cleanCopy().copy(partyId = UUID.randomUUID())) }
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("party")
        assertThatThrownBy {
            onEventLoop { repository.updateScanEvidence(pending.cleanCopy().copy(content = byteArrayOf(9))) }
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("bytes")
    }

    private fun document() = PartyDocumentFile(
        id = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        documentType = DocumentType.PASSPORT,
        fileName = "legacy.pdf",
        mimeType = "application/pdf",
        content = byteArrayOf(1, 2, 3),
        uploadedAt = Instant.parse("2026-01-01T00:00:00Z"),
    )

    private fun PartyDocumentFile.cleanCopy() = copy(
        scanStatus = DocumentScanStatus.CLEAN,
        contentSha256 = SHA256,
        scannedAt = Instant.parse("2026-12-15T10:00:00Z"),
        scanSignature = "OK",
    )

    private companion object {
        val SHA256 = "a".repeat(64)
    }
}
