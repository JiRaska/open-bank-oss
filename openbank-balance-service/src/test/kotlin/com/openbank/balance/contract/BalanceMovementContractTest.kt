// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.contract

import com.openbank.balance.infrastructure.rest.BalanceOperationRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal

class BalanceMovementContractTest {
    @Test
    fun `credit and debit accept the native DTO without an unused description`() {
        val spec = File("src/main/resources/openapi.yaml").readText()
        for (operation in listOf("credit", "debit")) {
            val post = spec.substringAfter("  /api/v1/balances/{accountId}/$operation:", "")
                .substringBefore("      responses:")
            assertThat(post).contains("    post:", "#/components/schemas/MoneyMovementRequest")
        }
        val dto = BalanceOperationRequest(BigDecimal.ONE, "EUR", "reference")
        val schema = spec.substringAfter("    MoneyMovementRequest:", "").substringBefore("\n\n")
        val required = schema.substringAfter("required: [", "").substringBefore("]").split(", ")
        assertThat(required).containsExactlyInAnyOrderElementsOf(dto.javaClass.declaredFields.map { it.name })
        assertThat(schema.substringAfter("        description:", "")).contains("deprecated: true")
    }
}
