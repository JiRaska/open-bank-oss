// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.contract

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class CreditOfficerContractTest {
    private val openapi = File("src/main/resources/openapi.yaml").readText()

    @Test
    fun `generate request body is required like the implemented resource contract`() {
        val operation = openapi.substringAfter("/agent/credit-officer/{applicationId}/briefs:")
            .substringBefore("\n  /agent/credit-officer/")

        assertThat(operation).contains("requestBody:\n        required: true")
    }

    @Test
    fun `unauthorized and unknown brief requests have negative responses`() {
        assertThat(openapi.substringAfter("/agent/credit-officer/applications/{applicationId}/briefs/latest:"))
            .contains("\"401\":", "\"403\":", "\"404\":")
    }

    @Test
    fun `officer brief contract exposes only drafting and feedback operations`() {
        assertThat(openapi).contains("/agent/credit-officer/capability:")
            .contains("/agent/credit-officer/{applicationId}/briefs:")
            .contains("/agent/credit-officer/applications/{applicationId}/briefs/latest:")
            .contains("/agent/credit-officer/briefs/{briefId}:")
            .contains("/agent/credit-officer/briefs/{briefId}/feedback:")
            .contains("CreditOfficerBrief:")
            .contains("enum: [ACCEPT, EDIT, REJECT]")
        val brief = openapi.substringAfter("    CreditOfficerBrief:").substringBefore("\n    ", "missing")
        assertThat(brief).doesNotContain("creditVerdict", "approve", "decline")
    }
}
