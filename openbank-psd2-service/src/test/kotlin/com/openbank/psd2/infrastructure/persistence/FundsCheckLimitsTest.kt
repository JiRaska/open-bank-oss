// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class FundsCheckLimitsTest {
    @Test
    fun `a limit outside its range stops the start`() {
        listOf(0 to 3, -1 to 3, 101 to 3, 30 to 0, 30 to -1, 30 to 11).forEach { (questions, refusals) ->
            assertThatThrownBy { FundsCheckLimits(questions, refusals) }.describedAs("$questions, $refusals")
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `the ends of both ranges are accepted`() {
        listOf(1 to 1, 30 to 3, 100 to 10).forEach { (questions, refusals) ->
            assertThatCode { FundsCheckLimits(questions, refusals) }.doesNotThrowAnyException()
        }
    }
}
