// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.usecase.TaxIdProtection
import com.openbank.party.infrastructure.security.TaxIdVaultProducer
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional

/** #16898: after `V35` a pod starts only in `encrypted`, and only with a usable pepper. */
class PartyTaxIdPlaintextBootIT {

    @Test
    fun `plaintext and dual refuse to start after the contract migration`() {
        listOf("plaintext", "dual").forEach { mode ->
            assertThatThrownBy { wire(mode, pepper = "p".repeat(32)) }
                .describedAs(mode)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("must be encrypted")
        }
    }

    @Test
    fun `encrypted mode still refuses to start without a pepper`() {
        assertThatThrownBy { wire("encrypted", pepper = null) }
            .isInstanceOf(IllegalStateException::class.java)
        val protection = wire("encrypted", pepper = "p".repeat(32))
        assertThat(protection).isInstanceOf(TaxIdProtection::class.java)
        assertThatCode { wire("encrypted", pepper = "p".repeat(32)) }.doesNotThrowAnyException()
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
}
