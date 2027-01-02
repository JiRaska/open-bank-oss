// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.contract

import com.openbank.balance.infrastructure.rest.BalanceOperationRequest
import com.openbank.balance.infrastructure.rest.BalanceResource
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal

class BalanceMovementContractTest {
    private val spec = File("src/main/resources/openapi.yaml").readText()
    private val operations = listOf("credit", "debit")

    private fun movement(operation: String) = spec.substringAfter("  /api/v1/balances/{accountId}/$operation:", "")
        .substringBefore("\n  /")

    @Test
    fun `a viewer cannot credit or debit and both operations advertise 403`() {
        for (operation in operations) {
            val endpoint = BalanceResource::class.java.declaredMethods.single { it.name == operation }
            val roles = requireNotNull(endpoint.getAnnotation(RolesAllowed::class.java))
            assertThat(roles.value.toList()).describedAs(operation).doesNotContain(Roles.VIEWER)
            val responses = movement(operation).substringAfter("      responses:", "")
            assertThat(responses).describedAs(operation)
                .contains("        '403':\n          \$ref: '#/components/responses/Forbidden'")
        }
    }

    @Test
    fun `credit and debit accept the native DTO without an unused description`() {
        for (operation in operations) {
            val post = movement(operation).substringBefore("      responses:")
            assertThat(post).contains("    post:", "#/components/schemas/MoneyMovementRequest")
        }
        val dto = BalanceOperationRequest(BigDecimal.ONE, "EUR", "reference")
        val schema = spec.substringAfter("    MoneyMovementRequest:", "").substringBefore("\n\n")
        val required = schema.substringAfter("required: [", "").substringBefore("]").split(", ")
        assertThat(required).containsExactlyInAnyOrderElementsOf(dto.javaClass.declaredFields.map { it.name })
        assertThat(schema.substringAfter("        description:", "")).contains("deprecated: true")
    }
}
