// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Optional
import java.util.UUID

class SyntheticHoldScopeTest {
    private val source = UUID.randomUUID()
    private val returnSource = UUID.randomUUID()

    @Test
    fun `unconfigured and legacy single-account modes keep their scope`() {
        val disabled = scope(enabled = false)
        assertThat(disabled.enabled).isFalse()
        assertThat(disabled.accountIds).isEmpty()
        assertThat(scope(source = source).accountIds).containsExactly(source)
    }

    @Test
    fun `disabled placement preserves cleanup for the pinned pair`() {
        val disabled = scope(source, returnSource, enabled = false)
        assertThat(disabled.enabled).isFalse()
        assertThat(disabled.accountIds).containsExactlyInAnyOrder(source, returnSource)
        assertThat(disabled.accountIds).doesNotContain(UUID.randomUUID())
    }

    @Test
    fun `orphaned duplicate and nil fixture bindings are rejected`() {
        assertThrows<IllegalArgumentException> { scope(returnSource = returnSource) }
        assertThrows<IllegalArgumentException> { scope(source = source, returnSource = source) }
        assertThrows<IllegalArgumentException> { scope(source = UUID(0, 0)) }
    }

    private fun scope(source: UUID? = null, returnSource: UUID? = null, enabled: Boolean = true) =
        SyntheticHoldScope(enabled, Optional.ofNullable(source), Optional.ofNullable(returnSource))
}
