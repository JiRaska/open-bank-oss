// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.domain.reconcile

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class UnbackedPostingsTest {
    @Test
    fun `postings whose transaction id is not backed are returned, ids compared case-insensitively`() {
        val found = UnbackedPostings.find(listOf("AB", "cd", "ef"), { it }, setOf("ab", "CD"))
        assertThat(found).containsExactly("ef")
    }

    @Test
    fun `nothing backed means every posting is unbacked`() {
        assertThat(UnbackedPostings.find(listOf("a", "b"), { it }, emptySet())).containsExactly("a", "b")
    }
}
