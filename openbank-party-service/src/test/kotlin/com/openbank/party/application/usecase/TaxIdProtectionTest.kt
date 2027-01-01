// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.security.FieldProtectionException
import com.openbank.libs.testing.security.LocalAesGcmFieldProtector
import com.openbank.party.application.port.out.TaxIdBackfillOutcome
import com.openbank.party.application.port.out.TaxIdBackfillProgress
import com.openbank.party.application.port.out.TaxIdBackfillRepository
import com.openbank.party.application.port.out.TaxIdBackfillRow
import com.openbank.party.application.port.out.TaxIdFailureReason
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdOperation
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.domain.model.TaxIdStorageMode
import com.openbank.party.infrastructure.security.FieldProtectorTaxIdVault
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class TaxIdProtectionTest {
    private val party = UUID.randomUUID()
    private val value = "CZ 980-002/TST"

    private class Metrics : TaxIdMetricsPort {
        var failedSeals = 0
        val failedRequests = mutableListOf<Pair<TaxIdOperation, TaxIdFailureReason>>()
        val outcomes = mutableListOf<TaxIdBackfillOutcome>()
        override fun sealFailed() {
            failedSeals++
        }
        override fun requestFailed(operation: TaxIdOperation, reason: TaxIdFailureReason) {
            failedRequests += operation to reason
        }
        override fun backfillRow(outcome: TaxIdBackfillOutcome) {
            outcomes += outcome
        }
        override fun backfillProgress(progress: TaxIdBackfillProgress) = Unit
    }

    private val metrics = Metrics()
    private val vault = FieldProtectorTaxIdVault(
        LocalAesGcmFieldProtector(mapOf(1 to ByteArray(32) { 3 }), ByteArray(32) { 7 }),
    )

    private class DownVault(private val real: TaxIdVault) : TaxIdVault by real {
        override suspend fun seal(partyId: UUID, taxId: String): String = throw FieldProtectionException("down")
    }

    @Test
    fun `plaintext mode needs no key service and the other modes refuse to start without one`() {
        val none = FieldProtectorTaxIdVault(null)
        val stored = runBlocking {
            TaxIdProtection(none, TaxIdStorageMode.PLAINTEXT, metrics).forWrite(party, value)
        }
        assertThat(stored).isEqualTo(StoredTaxId(plaintext = value))
        listOf(TaxIdStorageMode.DUAL, TaxIdStorageMode.ENCRYPTED).forEach { mode ->
            assertThatThrownBy { TaxIdProtection(none, mode, metrics) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `encrypted mode stores no plaintext and the search index matches however the value is typed`(): Unit =
        runBlocking {
            val protection = TaxIdProtection(vault, TaxIdStorageMode.ENCRYPTED, metrics)
            val stored = protection.forWrite(party, value)
            assertThat(stored.plaintext).isNull()
            assertThat(stored.ciphertext).startsWith("vault:v1:").doesNotContain("980002")
            assertThat(protection.searchIndex("cz980002tst")).isEqualTo(stored.blindIndex)
            assertThat(protection.reveal(party, stored)).isEqualTo(value)
        }

    @Test
    fun `a ciphertext moved to another party does not open even when a plaintext sits next to it`() {
        val protection = TaxIdProtection(vault, TaxIdStorageMode.DUAL, metrics)
        val stored = runBlocking { protection.forWrite(party, value) }
        assertThatThrownBy { runBlocking { protection.reveal(UUID.randomUUID(), stored) } }
            .isInstanceOf(Unavailable::class.java)
        assertThat(metrics.failedRequests).containsExactly(TaxIdOperation.OPEN to TaxIdFailureReason.REJECTED)
    }

    @Test
    fun `a key service failure keeps the plaintext in dual mode and fails the write in encrypted mode`() {
        val down = DownVault(vault)
        val stored = runBlocking { TaxIdProtection(down, TaxIdStorageMode.DUAL, metrics).forWrite(party, value) }
        assertThat(stored).isEqualTo(StoredTaxId(plaintext = value))
        assertThat(metrics.failedSeals).isEqualTo(1)
        val encrypted = TaxIdProtection(down, TaxIdStorageMode.ENCRYPTED, metrics)
        // The dual write above is counted as a failed seal only: its caller got an answer.
        assertThat(metrics.failedRequests).isEmpty()
        assertThatThrownBy { runBlocking { encrypted.forWrite(party, value) } }
            .isInstanceOf(Unavailable::class.java)
        assertThat(metrics.failedRequests).containsExactly(TaxIdOperation.SEAL to TaxIdFailureReason.UNAVAILABLE)
    }

    @Test
    fun `a value that opens is not counted as a failure`(): Unit = runBlocking {
        val protection = TaxIdProtection(vault, TaxIdStorageMode.ENCRYPTED, metrics)
        assertThat(protection.reveal(party, protection.forWrite(party, value))).isEqualTo(value)
        assertThat(metrics.failedRequests).isEmpty()
        assertThat(metrics.failedSeals).isZero()
    }

    @Test
    fun `the stored form never prints its values`() {
        assertThat(StoredTaxId("secret-a", "secret-b", "secret-c").toString()).doesNotContain("secret")
    }

    @Test
    fun `the backfill refuses a key that does not bind a ciphertext to its party`() {
        val unbound = object : TaxIdVault by vault {
            private val shared = UUID(9, 9)
            override suspend fun seal(partyId: UUID, taxId: String) = vault.seal(shared, taxId)
            override suspend fun open(partyId: UUID, ciphertext: String) = vault.open(shared, ciphertext)
        }
        val rows = Rows()
        assertThatThrownBy { runBlocking { backfill(unbound, rows).run(10, 10) } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("bind")
        assertThat(rows.reads).isZero()
    }

    @Test
    fun `an existing ciphertext that opens to something else is reported and not marked verified`(): Unit =
        runBlocking {
            val other = TaxIdProtection(vault, TaxIdStorageMode.ENCRYPTED, metrics).forWrite(party, "OTHER-12345")
            val rows = Rows(TaxIdBackfillRow(1, party, other.copy(plaintext = value)))
            backfill(vault, rows).run(10, 10)
            assertThat(metrics.outcomes).containsExactly(TaxIdBackfillOutcome.MISMATCH)
            assertThat(rows.stored).isEmpty()
        }

    @Test
    fun `a key service that cannot be asked is not a proof of the row binding`() {
        val opened = AtomicInteger()
        val flaky = object : TaxIdVault by vault {
            override suspend fun open(partyId: UUID, ciphertext: String): String {
                if (opened.incrementAndGet() > 1) throw FieldProtectionException("timeout")
                return vault.open(partyId, ciphertext)
            }
        }
        val rows = Rows()
        assertThatThrownBy { runBlocking { backfill(flaky, rows).run(10, 10) } }
            .isInstanceOf(FieldProtectionException::class.java).hasMessage("timeout")
        assertThat(rows.reads).isZero()
    }

    @Test
    fun `rows that keep failing do not hold up the rows behind them`(): Unit = runBlocking {
        val rows = Rows(*pending(3))
        val backfill = backfill(FailingFor(vault, rows.parties.take(2)), rows)

        backfill.run(batchSize = 2, maxRows = 2)
        assertThat(rows.verified).isEmpty()
        backfill.run(batchSize = 2, maxRows = 2)
        assertThat(rows.verified).containsExactly(rows.parties[2])
        // After the last row it comes back to the failed ones.
        backfill.run(batchSize = 2, maxRows = 2)
        assertThat(metrics.outcomes.count { it == TaxIdBackfillOutcome.FAILED }).isEqualTo(4)
    }

    @Test
    fun `an outage ends the run early and the next run goes on behind it`() {
        val rows = Rows(*pending(8))
        val backfill = backfill(FailingFor(vault, rows.parties.take(5)), rows)

        assertThatThrownBy { runBlocking { backfill.run(10, 10) } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("5 rows in a row")
        assertThat(metrics.outcomes).hasSize(5)
        runBlocking { backfill.run(10, 10) }
        assertThat(rows.verified).isEqualTo(rows.parties.drop(5))
    }

    private fun pending(count: Int) =
        Array(count) { TaxIdBackfillRow(it + 1L, UUID.randomUUID(), StoredTaxId(plaintext = "TST$it")) }

    private class FailingFor(private val real: TaxIdVault, private val parties: List<UUID>) : TaxIdVault by real {
        override suspend fun seal(partyId: UUID, taxId: String): String =
            if (partyId in parties) throw FieldProtectionException("down") else real.seal(partyId, taxId)
    }

    private fun backfill(vault: TaxIdVault, rows: Rows) = TaxIdBackfill(
        rows,
        vault,
        TaxIdProtection(vault, TaxIdStorageMode.DUAL, metrics),
        metrics,
        Clock.systemUTC(),
    )

    private class Rows(private vararg val pending: TaxIdBackfillRow) : TaxIdBackfillRepository {
        var reads = 0
        val stored = mutableListOf<StoredTaxId>()
        val verified = mutableListOf<UUID>()
        val parties = pending.map { it.partyId }
        override suspend fun nextUnverified(afterRowId: Long, limit: Int): List<TaxIdBackfillRow> {
            reads++
            return pending.filter { it.rowId > afterRowId && it.partyId !in verified }.take(limit)
        }
        override suspend fun storeVerified(row: TaxIdBackfillRow, verified: StoredTaxId, at: Instant) =
            stored.add(verified) && this.verified.add(row.partyId)
        override suspend fun progress() = TaxIdBackfillProgress(0, 0)
    }
}
