// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.application.usecase.TaxIdProtection
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.infrastructure.security.FieldProtectorTaxIdVault
import com.openbank.party.infrastructure.security.TaxIdVaultProducer
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.UUID

/** #16898: the key service address may be deployed before the pepper. In `plaintext` the service must start. */
@QuarkusTest
@TestProfile(PartyTaxIdPlaintextBootIT.AddressWithoutPepper::class)
class PartyTaxIdPlaintextBootIT {

    class AddressWithoutPepper : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.party.tax-id.storage-mode" to "plaintext",
            "openbank.party.tax-id.openbao.address" to "https://key-service.invalid:8203",
        )
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_tax_id_boot_it"),
            ),
        )
    }

    @Inject
    lateinit var protection: TaxIdProtection

    @Inject
    lateinit var vault: TaxIdVault

    @Test
    fun `plaintext mode starts without a pepper and writes as before`() {
        // The producer of the service itself, not a test double.
        assertThat(vault).isInstanceOf(FieldProtectorTaxIdVault::class.java)
        assertThat(vault.available).isFalse()
        assertThat(runBlocking { protection.forWrite(UUID.randomUUID(), VALUE) })
            .isEqualTo(StoredTaxId(plaintext = VALUE))
    }

    @Test
    fun `the modes that write a ciphertext still refuse to start without a pepper`() {
        listOf("dual", "encrypted").forEach { mode ->
            assertThatThrownBy { wire(mode, pepper = null) }
                .describedAs(mode).isInstanceOf(IllegalStateException::class.java)
            assertThatCode { wire(mode, pepper = "p".repeat(32)) }.describedAs(mode).doesNotThrowAnyException()
        }
    }

    private fun wire(mode: String, pepper: String?): TaxIdProtection {
        val producer = TaxIdVaultProducer(
            mode,
            Optional.of("https://key-service.invalid:8203"),
            Optional.empty(),
            "party-tax-id",
            "party-tax-id",
            Optional.ofNullable(pepper),
        )
        return producer.protection(producer.vault(), mockk<TaxIdMetricsPort>())
    }

    private companion object {
        const val VALUE = "CZ-TEST-1"
    }
}
