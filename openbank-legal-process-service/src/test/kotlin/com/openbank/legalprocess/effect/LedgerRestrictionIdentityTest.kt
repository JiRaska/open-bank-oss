// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.util.Optional

/** LegalRestrictionIdentityMissing reads this gauge: 0 for an absent or blank credential, 1 otherwise. */
class LedgerRestrictionIdentityTest {
    @Test
    fun `absent and blank credentials read 0 and a present one reads 1`() {
        mapOf(Optional.empty<String>() to 0.0, Optional.of("  ") to 0.0, Optional.of("present") to 1.0)
            .forEach { (secret, expected) ->
                val registry = SimpleMeterRegistry()
                val identity = LedgerRestrictionIdentity(secret, registry)
                assertEquals(expected == 1.0, identity.configured)
                assertEquals(expected, registry.get(GAUGE).gauge().value())
            }
    }

    @Test
    fun `the gauge exists from construction so a cold pod never reads absent`() {
        val registry = SimpleMeterRegistry()
        LedgerRestrictionIdentity(Optional.empty(), registry)
        assertNotNull(registry.find(GAUGE).gauge())
    }

    private companion object {
        const val GAUGE = "openbank.legal.process.ledger.restriction.identity.configured"
    }
}
