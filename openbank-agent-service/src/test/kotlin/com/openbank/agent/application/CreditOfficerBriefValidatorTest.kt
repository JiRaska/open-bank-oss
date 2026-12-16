// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.agent.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class CreditOfficerBriefValidatorTest {
    private val mapper = ObjectMapper().registerKotlinModule()
    private val validator = CreditOfficerBriefValidator(mapper)
    private val dossier = mapper.readTree(
        """
        {
          "schemaVersion": 1,
          "applicationId": "00000000-0000-0000-0000-000000000001",
          "facts": [
            {"pointer":"/financial/requestedAmount","label":"Requested amount","value":"180000.00"},
            {"pointer":"/application/status","label":"Lifecycle state","value":"ASSESSMENT"}
          ],
          "openItems": [{"code":"VERIFIED_INCOME_MISSING","message":"Income missing","disposition":"REFER"}],
          "policy": {"outcome":"REFER","reasons":["INCOME_UNVERIFIED"],"matchedRuleIds":[],"policyVersions":{},"inputSnapshotHash":"abc"}
        }
        """.trimIndent(),
    )

    private fun valid() =
        """
        {
          "summary":"Application requires officer review.",
          "facts":[{"text":"Requested amount is 180000.00 CZK.","pointer":"/financial/requestedAmount","value":"180000.00"}],
          "openItems":[{"code":"VERIFIED_INCOME_MISSING","message":"Income is not verified.","disposition":"REFER"}],
          "memo":"Review verified income before any decision.",
          "customerExplanation":"We need additional evidence before reviewing your application."
        }
        """.trimIndent()

    @Test
    fun `valid brief preserves model text and copies policy and sources from dossier`() {
        val result = validator.validate(valid(), dossier)

        assertThat(result["summary"].asText()).isEqualTo("Application requires officer review.")
        assertThat(result["policy"]["outcome"].asText()).isEqualTo("REFER")
        assertThat(result["sources"][0]["value"].asText()).isEqualTo("180000.00")
        assertThat(result["dossierOpenItems"][0]["code"].asText()).isEqualTo("VERIFIED_INCOME_MISSING")
        assertThat(result.has("creditVerdict")).isFalse()
    }

    @Test
    fun `fabricated value at an existing pointer is rejected`() {
        val raw = valid().replace("\"value\":\"180000.00\"}", "\"value\":\"999999.00\"}")

        assertThatThrownBy { validator.validate(raw, dossier) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("does not match source")
    }

    @Test
    fun `unknown pointer is rejected`() {
        val raw = valid().replace("/financial/requestedAmount", "/financial/fabricated")

        assertThatThrownBy { validator.validate(raw, dossier) }
            .hasMessageContaining("unknown citation pointer")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{\"summary\":\"x\"}",
            "{\"summary\":\"x\",\"creditVerdict\":\"APPROVE\",\"facts\":[],\"openItems\":[],\"memo\":\"x\",\"customerExplanation\":\"x\"}",
            "```json\n{\"summary\":\"x\"}\n```",
        ],
    )
    fun `malformed or incomplete output fails closed`(raw: String) {
        assertThatThrownBy { validator.validate(raw, dossier) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
