// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import io.restassured.RestAssured
import org.assertj.core.api.Assertions.assertThat
import java.math.BigDecimal
import java.util.UUID

internal fun submitAdmissionPayment(
    debtorAccountId: UUID = UUID.randomUUID(),
    creditorName: String = "Brno Utility",
    amount: BigDecimal = BigDecimal("1234.56"),
    idempotencyKey: String = "admission-it-${UUID.randomUUID()}",
    customerScope: String? = null,
    creditorBankCode: String = "0100",
): UUID {
    val scope = customerScope?.let { """"customerSubmissionScope": "$it",""" }.orEmpty()
    val response = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", idempotencyKey)
        .body(
            """
            {
              $scope
              "debtorAccountId": "$debtorAccountId",
              "debtorAccountNumber": "1234567899",
              "debtorBankCode": "0800",
              "debtorName": "Alice Example",
              "creditorAccountNumber": "9876543211",
              "creditorBankCode": "$creditorBankCode",
              "creditorName": "$creditorName",
              "amount": $amount,
              "currency": "CZK",
              "variableSymbol": "2026001",
              "specificSymbol": null,
              "constantSymbol": "0308",
              "messageForPayee": "Utility bill",
              "priority": "STANDARD",
              "transferScope": null,
              "technicalAccountCode": null,
              "statementLabel": "Monthly settlement",
              "endToEndId": "E2E-ADMISSION-IT"
            }
            """.trimIndent(),
        )
        .post("/api/v1/domestic-payments")
    assertThat(response.statusCode).isEqualTo(201)
    return UUID.fromString(response.jsonPath().getString("id"))
}
