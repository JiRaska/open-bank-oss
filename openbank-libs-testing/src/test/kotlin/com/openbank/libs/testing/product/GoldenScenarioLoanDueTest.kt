// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.product

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** A golden scenario refuses a malformed `loanDue` when it is read, not later during evaluation. */
class GoldenScenarioLoanDueTest {

    private val golden = checkNotNull(javaClass.getResourceAsStream("/product-golden/fee-with-waiver.json"))
        .readBytes().toString(Charsets.UTF_8)

    private fun withDue(due: String): String {
        val stated = golden.replaceFirst(Regex("\"state\"\\s*:\\s*\\{"), "\"state\": { \"loanDue\": $due,")
        assertThat(stated).isNotEqualTo(golden)
        return stated
    }

    @Test
    fun `a stated loanDue is read`() {
        val due = """{"fees":"1","penalty":"2","interest":"3","principal":"4"}"""
        assertThat(GoldenScenario.parse(withDue(due)).initialState.loanDue?.principal).isEqualByComparingTo("4")
    }

    @Test
    fun `a loanDue that is not an object is refused`() {
        assertThatThrownBy { GoldenScenario.parse(withDue("5")) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("loanDue must be an object")
    }
}
