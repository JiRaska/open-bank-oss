// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class Iso20022ValidatorReuseTest {
    private val validator = Iso20022Validator.forSchema(Pacs008Builder.SCHEMA_RESOURCE)
    private val valid = requireNotNull(javaClass.getResource("/iso20022/golden/pacs008-sct-inst.xml")).readText()

    @Test
    fun `a warm validator rejects a DOCTYPE and then validates the next document`() {
        repeat(3) { assertThat(validator.validate(valid)).isEqualTo(Iso20022ValidationResult.Valid) }
        val withDtd = valid.replace("<Document ", "<!DOCTYPE Document><Document ")
        val rejected = validator.validate(withDtd) as Iso20022ValidationResult.Invalid
        assertThat(rejected.errors.joinToString()).contains("DOCTYPE")
        assertThat(validator.validate(valid)).isEqualTo(Iso20022ValidationResult.Valid)
    }

    @Test
    fun `concurrent callers get only their own errors and recover after rejection`() {
        val inputs = listOf(valid, valid.replace("12.34", "bad-amount"), valid.replace("Ccy=\"EUR\"", "Ccy=\"E\""))
        val expected = inputs.map { Iso20022Validator.forSchema(Pacs008Builder.SCHEMA_RESOURCE).validate(it) }
        assertThat(expected.first()).isEqualTo(Iso20022ValidationResult.Valid)
        assertThat(expected.drop(1)).allMatch { it is Iso20022ValidationResult.Invalid }
        assertThat(expected).doesNotHaveDuplicates()

        Executors.newFixedThreadPool(4).use { pool ->
            val tasks = List(48) { index ->
                Callable {
                    val result = validator.validate(inputs[index % inputs.size])
                    assertThat(validator.validate(valid)).isEqualTo(Iso20022ValidationResult.Valid)
                    result
                }
            }
            pool.invokeAll(tasks).forEachIndexed { index, future ->
                assertThat(future.get()).isEqualTo(expected[index % inputs.size])
            }
        }
    }
}
