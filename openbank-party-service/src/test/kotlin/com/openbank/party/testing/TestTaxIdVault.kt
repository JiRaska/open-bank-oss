// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.testing

import com.openbank.libs.testing.security.LocalAesGcmFieldProtector
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.infrastructure.security.FieldProtectorTaxIdVault
import io.quarkus.test.Mock
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Test-scope [TaxIdVault] so Quarkus tests can start in the encrypted mode that `V35` requires.
 * Production still uses OpenBao Transit.
 */
@Mock
@ApplicationScoped
class TestTaxIdVault : TaxIdVault {
    private val real = FieldProtectorTaxIdVault(
        LocalAesGcmFieldProtector(mapOf(1 to ByteArray(32) { 3 }), ByteArray(32) { 7 }),
    )

    override val available get() = true
    override suspend fun seal(partyId: UUID, taxId: String) = real.seal(partyId, taxId)
    override suspend fun open(partyId: UUID, ciphertext: String) = real.open(partyId, ciphertext)
    override fun index(normalized: String) = real.index(normalized)
}
