// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * The backfill as the real scheduler starts it (#16898): calling the job directly would supply the Vert.x
 * context that a scheduled method has to bring itself. Two failing rows fill a whole run, so the third is
 * reached only when a run goes on behind them.
 */
@QuarkusTest
@TestProfile(TaxIdBackfillSchedulerIT.Profile::class)
class TaxIdBackfillSchedulerIT {

    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun getEnabledAlternatives() = setOf(PartyTaxIdProtectionIT.FaultyVault::class.java)
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.party.tax-id.storage-mode" to "encrypted",
            "openbank.party.tax-id.backfill.enabled" to "true",
            "openbank.party.tax-id.backfill.every" to "1s",
            "openbank.party.tax-id.backfill.initial-delay" to "1s",
            "openbank.party.tax-id.backfill.batch-size" to "2",
            "openbank.party.tax-id.backfill.max-rows-per-run" to "2",
        )
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_tax_id_scheduler_it"),
            ),
        )
    }

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var vault: PartyTaxIdProtectionIT.FaultyVault

    @Test
    fun `the scheduled backfill reaches a row behind failing ones and seals those once the key service is back`() {
        val ids = List(3) { UUID.randomUUID() }
        vault.down += ids.take(2)
        dataSource.connection.use { c ->
            c.autoCommit = false
            ids.forEach { id ->
                c.createStatement().executeUpdate(
                    "INSERT INTO parties (id, party_id, party_type, legal_name, email, tax_id) VALUES " +
                        "(nextval('parties_seq'), '$id', 'COMPANY', 'Legacy', 'legacy.$id@openbank.test', 'TST1')",
                )
            }
            c.commit()
        }

        waitFor { verified(ids[2]) }
        assertThat(ids.take(2).map(::verified)).containsExactly(false, false)

        vault.down.clear()
        waitFor { ids.all(::verified) }
    }

    private fun waitFor(condition: () -> Boolean) {
        val giveUp = Instant.now().plus(Duration.ofSeconds(30))
        while (!condition() && Instant.now().isBefore(giveUp)) Thread.sleep(200)
        assertThat(condition()).describedAs("the scheduled run did not get there in 30 s").isTrue()
    }

    private fun verified(id: UUID): Boolean = dataSource.connection.use { c ->
        c.createStatement().executeQuery(
            "SELECT tax_id_verified_at IS NOT NULL AND tax_id_ciphertext IS NOT NULL FROM parties " +
                "WHERE party_id = '$id'",
        ).let { it.next() && it.getBoolean(1) }
    }
}
