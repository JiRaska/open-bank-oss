// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.contract

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/** Pins the additive protected-funds API without booting the service. */
class LegalFundsContractTest {
    private val openapi = File("src/main/resources/openapi.yaml").readText()

    @Test
    fun `contract version includes the legal funds minor`() {
        val version = Regex("""(?m)^\s+version:\s*"?([^"\s]+)"?\s*$""")
            .find(openapi)
            ?.groupValues
            ?.get(1)
        assertThat(version).isNotNull()
        val parts = version!!.split('.').map(String::toInt)
        assertThat(parts).hasSize(3)
        assertThat(parts[0] * MAJOR_WEIGHT + parts[1] * MINOR_WEIGHT + parts[2])
            .describedAs("protected funds add four routes and must carry at least API 1.19.0")
            .isGreaterThanOrEqualTo(MAJOR_WEIGHT + 19 * MINOR_WEIGHT)
    }

    @Test
    fun `all four legal routes are published with their HTTP methods`() {
        val routes = mapOf(
            "/api/v1/balances/legal/proceedings/{proceedingsId}:" to "put:",
            "/api/v1/balances/legal/debits:" to "post:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-requests:" to "post:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-approvals:" to "post:",
        )
        routes.forEach { (route, verb) ->
            val operation = openapi.substringAfter("  $route", "")
                .substringBefore("\n  /api/", "")
            assertThat(operation).describedAs(route).isNotEmpty()
            assertThat(operation).describedAs(route).contains("    $verb")
        }
    }

    @Test
    fun `every legal route rejects missing credentials and denied identity`() {
        val routes = listOf(
            "/api/v1/balances/legal/proceedings/{proceedingsId}:",
            "/api/v1/balances/legal/debits:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-requests:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-approvals:",
        )
        routes.forEach { route ->
            val responses = openapi.substringAfter("  $route", "")
                .substringBefore("\n  /api/", "")
                .substringAfter("      responses:")
            assertThat(responses).describedAs("%s rejects missing credentials", route).contains("        '401':")
            assertThat(responses).describedAs("%s rejects denied identity", route).contains("        '403':")
        }
    }

    @Test
    fun `money path legal posts require an idempotency key`() {
        val routes = listOf(
            "/api/v1/balances/legal/debits:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-requests:",
            "/api/v1/balances/legal/disbursements/{transactionId}/void-approvals:",
        )
        routes.forEach { route ->
            val operation = openapi.substringAfter("  $route", "")
                .substringBefore("\n  /api/", "")
            assertThat(operation)
                .describedAs(route)
                .contains("{ name: Idempotency-Key, in: header, required: true")
        }
    }

    @Test
    fun `legal request response and exact posting schemas are published`() {
        val schemas = listOf(
            "LegalProceedingsRequest",
            "LegalProceedingsResponse",
            "LegalDebitRequest",
            "LegalDebitResponse",
            "LegalPosting",
            "LegalPostingLine",
            "LegalReleaseResponse",
        )
        schemas.forEach { schema ->
            assertThat(openapi).contains("    $schema:")
        }
        val proceedings = openapi.substringAfter("    LegalProceedingsRequest:")
            .substringBefore("\n    LegalProceedingsResponse:")
        assertThat(proceedings)
            .contains("additionalProperties: false")
            .contains("required: [revision, debtorPartyId, currency, deliveredOn, claimAmount, accountIds]")
        val debit = openapi.substringAfter("    LegalDebitRequest:")
            .substringBefore("\n    LegalPosting:")
        assertThat(debit)
            .contains("additionalProperties: false")
            .contains("required: [accountId, currency, amount, transactionId, posting]")
        assertThat(openapi.substringAfter("    LegalPosting:").substringBefore("\n    LegalPostingLine:"))
            .contains("required: [idempotencyKey, transactionId, entryDate, valueDate, createdBy, lines]")
    }

    @Test
    fun `release documentation uses current roles and ledger revocation outcomes`() {
        assertThat(openapi)
            .contains("ROLE_LEGAL_SUPERVISOR")
            .contains("ROLE_LEGAL_APPROVER")
            .contains("REVOKED")
            .contains("NONE")
            .contains("nearest verified value")
            .contains("provisional")
            .doesNotContain("EXPIRED_UNCONSUMED")
    }

    private companion object {
        const val MAJOR_WEIGHT = 1_000_000
        const val MINOR_WEIGHT = 1_000
    }
}
