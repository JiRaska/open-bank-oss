// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.contract

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** ADR-0401: the receipt read and the key set are part of the published contract. */
class ApprovalReceiptOpenApiTest {
    @Test
    fun `contract publishes the receipt read and the receipt key set`() {
        val contract = requireNotNull(javaClass.getResource("/openapi.yaml")).readText()
        assertThat(contract).contains("/api/v1/payment-proposal-receipts/{proposalId}:")
        assertThat(contract).contains("/api/v1/payment-proposal-receipts/keys:")
        assertThat(contract).contains("ApprovalReceiptView:")
        assertThat(contract).contains("ApprovalReceiptKeySet:")
        // The key window is what a verifier checks approvedAt against: it must be in the contract.
        assertThat(contract).contains("notBefore:").contains("notAfter:")
    }
}
